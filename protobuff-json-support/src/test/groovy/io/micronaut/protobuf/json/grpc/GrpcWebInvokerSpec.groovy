package io.micronaut.protobuf.json.grpc

import io.grpc.MethodDescriptor
import io.grpc.protobuf.ProtoUtils
import io.micronaut.inject.ExecutableMethod
import io.micronaut.protobuf.json.GrpcJsonConfiguration
import io.micronaut.protobuf.json.exception.MethodNotFoundException
import io.micronaut.protobuf.json.registry.GrpcServiceRegistry
import org.example.grpc.HelloRequest
import org.example.grpc.HelloResponse
import spock.lang.Specification

class GrpcWebInvokerSpec extends Specification {

    private static final MethodDescriptor<?, ?> TEST_DESCRIPTOR = MethodDescriptor.newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName("test.GreeterService", "sayHello"))
            .setRequestMarshaller(ProtoUtils.marshaller(HelloRequest.getDefaultInstance()))
            .setResponseMarshaller(ProtoUtils.marshaller(HelloResponse.getDefaultInstance()))
            .build()

    GrpcServiceRegistry registry = Mock()
    GrpcWebInvoker invoker = new GrpcWebInvoker(registry, null, new GrpcJsonConfiguration())

    def "parses protobuf request bytes with the registered method descriptor"() {
        given:
        HelloRequest request = HelloRequest.newBuilder().setName("Micronaut").build()
        ExecutableMethod executableMethod = Mock()
        def registeredMethod = new GrpcServiceRegistry.RegisteredMethod(executableMethod, TEST_DESCRIPTOR)
        registry.getRegisteredProtobufMethod("test.GreeterService", "sayHello") >> Optional.of(registeredMethod)

        when:
        def message = invoker.parseRequest("test.GreeterService", "sayHello", request.toByteArray())

        then:
        message == request
    }

    def "throws MethodNotFoundException when parsing bytes for an unregistered method"() {
        given:
        registry.getRegisteredProtobufMethod("test.GreeterService", "sayHello") >> Optional.empty()

        when:
        invoker.parseRequest("test.GreeterService", "sayHello", HelloRequest.getDefaultInstance().toByteArray())

        then:
        def e = thrown(MethodNotFoundException)
        e.message == "Method 'sayHello' not found"
    }
}
