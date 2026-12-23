package io.micronaut.protobuf.json

import com.google.protobuf.Message
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.grpc.stub.StreamObserver
import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.grpc.annotation.GrpcRestJsonExposed
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.HttpClient
import io.micronaut.protobuf.transcoding.library.Book
import io.micronaut.protobuf.transcoding.library.LibraryServiceGrpc
import io.micronaut.protobuf.transcoding.library.ListBooksRequest
import io.micronaut.runtime.server.EmbeddedServer
import jakarta.inject.Singleton
import org.example.grpc.NamingGrpc
import org.example.grpc.NamingRequest
import org.example.grpc.NamingResponse
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

class GrpcWebInterceptorSpec extends Specification {

    @Shared
    @AutoCleanup
    EmbeddedServer server = ApplicationContext.run(EmbeddedServer, [
            'spec.name'                               : 'GrpcWebInterceptorSpec',
            'grpc.server.port'                        : '${random.port}',
            'micronaut.grpc.json.max-response-bytes'  : 100,
            'micronaut.grpc.json.max-response-messages': 3,
            // The service runs on this executor too, so a request that kept its thread while waiting would time out.
            'micronaut.executors.blocking.type'       : 'fixed',
            'micronaut.executors.blocking.n-threads'  : 1,
    ], 'grpc-web-interceptors')

    @Shared
    @AutoCleanup
    HttpClient client = server.applicationContext.createBean(HttpClient, server.URL)

    SecuredNaming service = server.applicationContext.getBean(SecuredNaming)

    void setup() {
        service.calls = 0
    }

    void "a server interceptor rejects a gRPC-Web call before it reaches the service"() {
        when:
        String trailers = call('URLLookup', 'a', authorization)

        then:
        trailers.contains("grpc-status:16\r\n")
        service.calls == 0

        where:
        authorization << [null, 'Bearer wrong']
    }

    void "a server interceptor sees the HTTP headers and the protobuf method name"() {
        when:
        String trailers = call('URLLookup', 'a', 'Bearer secret')

        then:
        trailers.contains("grpc-status:0\r\n")
        service.calls == 1
        server.applicationContext.getBean(AuthInterceptor).lastMethod == 'org.example.grpc.Naming/URLLookup'
    }

    void "a method that is not exposed is unimplemented"() {
        expect:
        call('Import', 'a', 'Bearer secret').contains("grpc-status:12\r\n")
        service.calls == 0
    }

    void "a response over the size limit fails"() {
        expect:
        call('URLLookup', 'a' * 200, 'Bearer secret').contains("grpc-status:8\r\n")
    }

    void "a stream of #messages messages ends with status #status when the limit is 3"() {
        when:
        String trailers = call('library.v1.LibraryService/StreamBooks', ListBooksRequest.newBuilder().setPageSize(messages).build(), 'Bearer secret')

        then:
        trailers.contains("grpc-status:$status\r\n")

        where:
        messages | status
        3        | 0
        4        | 8
    }

    private String call(String method, String name, String authorization) {
        call("org.example.grpc.Naming/$method", NamingRequest.newBuilder().setName(name).build(), authorization)
    }

    /**
     * @return The trailers of the call
     */
    private String call(String path, Message request, String authorization) {
        byte[] message = request.toByteArray()
        byte[] payload = ByteBuffer.allocate(5 + message.length).put((byte) 0).putInt(message.length).put(message).array()
        def httpRequest = HttpRequest.POST("/grpc-web/$path", payload)
                .header('content-type', 'application/grpc-web+proto')
                .header('accept', 'application/grpc-web+proto')
        if (authorization != null) {
            httpRequest.header('authorization', authorization)
        }
        ByteBuffer buffer = ByteBuffer.wrap(client.toBlocking().exchange(httpRequest, byte[]).body())
        while (true) {
            boolean trailer = (buffer.get() & 0x80) != 0
            byte[] frame = new byte[buffer.getInt()]
            buffer.get(frame)
            if (trailer) {
                return new String(frame, StandardCharsets.US_ASCII)
            }
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'GrpcWebInterceptorSpec')
    static class SecuredNaming extends NamingGrpc.NamingImplBase {
        volatile int calls

        @GrpcRestJsonExposed
        @Override
        void uRLLookup(NamingRequest request, StreamObserver<NamingResponse> observer) {
            calls++
            observer.onNext(NamingResponse.newBuilder().setName(request.name).build())
            observer.onCompleted()
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'GrpcWebInterceptorSpec')
    static class StreamingLibrary extends LibraryServiceGrpc.LibraryServiceImplBase {

        @GrpcRestJsonExposed
        @Override
        void streamBooks(ListBooksRequest request, StreamObserver<Book> observer) {
            request.pageSize.times { observer.onNext(Book.newBuilder().setTitle('a').build()) }
            observer.onCompleted()
        }
    }

    @Singleton
    @Requires(property = 'spec.name', value = 'GrpcWebInterceptorSpec')
    static class AuthInterceptor implements ServerInterceptor {
        static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of('authorization', Metadata.ASCII_STRING_MARSHALLER)
        volatile String lastMethod

        @Override
        <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            lastMethod = call.methodDescriptor.fullMethodName
            if (headers.get(AUTHORIZATION) != 'Bearer secret') {
                throw Status.UNAUTHENTICATED.asRuntimeException()
            }
            next.startCall(call, headers)
        }
    }
}
