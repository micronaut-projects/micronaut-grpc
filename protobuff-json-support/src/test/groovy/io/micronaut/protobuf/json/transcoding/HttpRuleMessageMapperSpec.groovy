package io.micronaut.protobuf.json.transcoding

import com.google.protobuf.BoolValue
import com.google.protobuf.DescriptorProtos
import com.google.protobuf.Descriptors
import com.google.protobuf.Duration
import com.google.protobuf.DynamicMessage
import com.google.protobuf.FieldMask
import com.google.protobuf.Int64Value
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.ListValue
import com.google.protobuf.Message
import com.google.protobuf.NullValue
import com.google.protobuf.StringValue
import com.google.protobuf.Struct
import com.google.protobuf.Timestamp
import com.google.protobuf.Value
import io.micronaut.protobuf.transcoding.library.Book
import io.micronaut.protobuf.transcoding.library.CreateShelfRequest
import io.micronaut.protobuf.transcoding.library.LibraryServiceGrpc
import io.micronaut.protobuf.transcoding.library.ListBooksRequest
import spock.lang.Specification

class HttpRuleMessageMapperSpec extends Specification {

    HttpRuleMessageMapper mapper = new HttpRuleMessageMapper()

    void "field paths resolve by proto and JSON names"() {
        expect:
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'page_size').name == 'page_size'
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'pageSize').name == 'page_size'
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'paging.token').name == 'token'
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'paging.missing') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'page_size.nested') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'tags.nested') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, '.') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'page_size.') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, 'paging..token') == null
        HttpRuleMessageMapper.resolve(ListBooksRequest.descriptor, '') == null
    }

    void "query names made only of dots are ignored on a binding without bound fields"() {
        when:
        DynamicMessage request = mapper.request(method('ListPage', '', ''), [:], ['.': ['x'], '..': ['y'], page_size: ['7']], null)

        then:
        ListBooksRequest.parseFrom(request.toByteArray()).pageSize == 7
    }

    void "a whole-body binding requires a JSON object"() {
        when:
        mapper.request(method('CreateBook', '*', ''), [:], [:], '["not","an","object"]')

        then:
        thrown(InvalidProtocolBufferException)
    }

    void "a whole-body binding accepts the JSON form of the well-known type #type"() {
        when:
        DynamicMessage request = mapper.request(wellKnown(message), [:], [:], body)

        then:
        message.parserForType.parseFrom(request.toByteArray()) == message

        where:
        message                                                        | body
        Timestamp.newBuilder().setSeconds(1).build()                   | '"1970-01-01T00:00:01Z"'
        Duration.newBuilder().setSeconds(3).build()                    | '"3s"'
        FieldMask.newBuilder().addPaths('a').addPaths('b').build()     | '"a,b"'
        StringValue.of('text')                                         | '"text"'
        Int64Value.of(9007199254740993L)                               | '"9007199254740993"'
        BoolValue.of(true)                                             | 'true'
        ListValue.newBuilder().addValues(Value.newBuilder().setBoolValue(true)).build() | '[true]'
        Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build()  | 'null'
        Value.newBuilder().setStructValue(Struct.newBuilder().putFields('a', Value.newBuilder().setStringValue('b').build())).build() | '{"a":"b"}'
        Struct.newBuilder().putFields('a', Value.newBuilder().setStringValue('b').build()).build() | '{"a":"b"}'
        Timestamp.getDefaultInstance()                                 | null
        type = message.descriptorForType.name
    }

    void "a whole-body binding rejects a body that is not the JSON form of the well-known type"() {
        when:
        mapper.request(wellKnown(Timestamp.getDefaultInstance()), [:], [:], '{"seconds":1}')

        then:
        thrown(InvalidProtocolBufferException)
    }

    void "a path variable must name a request field"() {
        when:
        mapper.request(method('CreateBook', '', ''), [nope: '1'], [:], null)

        then:
        InvalidProtocolBufferException e = thrown()
        e.message.contains("Path variable 'nope'")
    }

    void "query parameters bound by the body field are ignored"() {
        when:
        DynamicMessage request = mapper.request(method('CreateShelf', 'shelf', ''), [:], ['shelf.name': ['ignored'], validate_only: ['true']], '{"name":"n"}')

        then:
        CreateShelfRequest.parseFrom(request.toByteArray()).shelf.name == 'n'
        CreateShelfRequest.parseFrom(request.toByteArray()).validateOnly
    }

    void "bound fields are compared by their canonical field path"() {
        when:
        DynamicMessage request = mapper.request(method('ListPage', '', ''),
                [page_size: '5', 'paging.page_token': 'p'],
                [pageSize: ['7'], 'paging.pageToken': ['q'], paging: ['ignored'], tags: ['a']],
                null)
        ListBooksRequest parsed = ListBooksRequest.parseFrom(request.toByteArray())

        then:
        parsed.pageSize == 5
        parsed.paging.pageToken == 'p'
        parsed.tagsList == ['a']
    }

    void "query parameters spelling the same field differently set it once"() {
        when:
        DynamicMessage request = mapper.request(method('ListPage', '', ''), [:], [pageSize: ['7'], page_size: ['8'], 'paging.pageToken': ['q'], 'paging.page_token': ['r']], null)
        ListBooksRequest parsed = ListBooksRequest.parseFrom(request.toByteArray())

        then:
        parsed.pageSize in [7, 8]
        parsed.paging.pageToken in ['q', 'r']
    }

    void "a path variable spelled with its JSON name sets the field once"() {
        when:
        DynamicMessage request = mapper.request(method('ListPage', '', ''), [pageSize: '5'], [page_size: ['7']], null)

        then:
        ListBooksRequest.parseFrom(request.toByteArray()).pageSize == 5
    }

    void "a path variable replaces a whole-body field given by its JSON name"() {
        when:
        DynamicMessage request = mapper.request(method('ListPage', '*', ''), [page_size: '5', 'paging.page_token': 'p'],
                [:], '{"pageSize":7,"paging":{"pageToken":"q","token":"t"}}')
        ListBooksRequest parsed = ListBooksRequest.parseFrom(request.toByteArray())

        then:
        parsed.pageSize == 5
        parsed.paging.pageToken == 'p'
        parsed.paging.token == 't'
    }

    void "an empty body leaves the body field unset"() {
        expect:
        mapper.request(method('CreateShelf', 'shelf', ''), [:], [:], '  ').allFields.isEmpty()
    }

    void "response_body renders default values and rejects unknown fields"() {
        given:
        DynamicMessage response = DynamicMessage.parseFrom(Book.descriptor, Book.getDefaultInstance().toByteArray())

        expect:
        mapper.response(method('CreateBook', '*', 'title'), response) == '""'
        mapper.response(method('CreateBook', '*', 'tags'), response) == '[]'

        when:
        mapper.response(method('CreateBook', '*', 'nope'), response)

        then:
        thrown(InvalidProtocolBufferException)
    }

    /**
     * A binding of a method that takes the type of a message.
     */
    private static TranscodedMethod wellKnown(Message message) {
        def file = DescriptorProtos.FileDescriptorProto.newBuilder()
                .setName('well_known.proto')
                .setSyntax('proto3')
                .addDependency(message.descriptorForType.file.name)
                .addService(DescriptorProtos.ServiceDescriptorProto.newBuilder().setName('WellKnown')
                        .addMethod(DescriptorProtos.MethodDescriptorProto.newBuilder().setName('Call')
                                .setInputType('.' + message.descriptorForType.fullName)
                                .setOutputType('.' + message.descriptorForType.fullName)))
                .build()
        def descriptor = Descriptors.FileDescriptor.buildFrom(file, [message.descriptorForType.file] as Descriptors.FileDescriptor[])
        new TranscodedMethod('POST', HttpRuleTemplate.parse('/x'), '*', '', null, descriptor.services[0].methods[0])
    }

    private static TranscodedMethod method(String name, String body, String responseBody) {
        def proto = LibraryServiceGrpc.serviceDescriptor.schemaDescriptor.serviceDescriptor.findMethodByName(name)
        new TranscodedMethod('POST', HttpRuleTemplate.parse('/x'), body, responseBody, null, proto)
    }
}
