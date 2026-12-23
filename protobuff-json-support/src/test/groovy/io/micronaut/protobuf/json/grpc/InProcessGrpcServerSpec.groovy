package io.micronaut.protobuf.json.grpc

import io.grpc.CallOptions
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.stub.ClientCalls
import io.grpc.stub.StreamObserver
import io.micronaut.http.netty.NettyHttpHeaders
import org.example.grpc.NamingGrpc
import org.example.grpc.NamingRequest
import org.example.grpc.NamingResponse
import spock.lang.AutoCleanup
import spock.lang.Specification

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class InProcessGrpcServerSpec extends Specification {

    @AutoCleanup('shutdownNow')
    ExecutorService executor = Executors.newSingleThreadExecutor()

    @AutoCleanup
    InProcessGrpcServer server

    HeaderCapture capture = new HeaderCapture()

    void "an explicit service definition replaces a bindable service of the same name"() {
        given:
        server = new InProcessGrpcServer([new Naming('bindable')], [new Naming('definition').bindService()], [], executor)

        expect:
        call(new NettyHttpHeaders()) == 'definition'
        server.services().size() == 1
    }

    void "headers named by any Connection header are not forwarded"() {
        given:
        server = new InProcessGrpcServer([new Naming('a')], [], [capture], executor)
        def headers = new NettyHttpHeaders()
        headers.add('Connection', 'close, X-First')
        headers.add('connection', 'x-SECOND ,x-third')
        ['X-First', 'x-second', 'X-Third', 'X-Kept'].each { headers.add(it, 'value') }

        when:
        call(headers)

        then:
        capture.names.findAll { it.startsWith('x-') || it == 'connection' } == ['x-kept'] as Set
    }

    private String call(NettyHttpHeaders headers) {
        ClientCalls.blockingUnaryCall(server.channel(headers), NamingGrpc.getURLLookupMethod(), CallOptions.DEFAULT, NamingRequest.defaultInstance).name
    }

    static class Naming extends NamingGrpc.NamingImplBase {
        private final String name

        Naming(String name) {
            this.name = name
        }

        @Override
        void uRLLookup(NamingRequest request, StreamObserver<NamingResponse> observer) {
            observer.onNext(NamingResponse.newBuilder().setName(name).build())
            observer.onCompleted()
        }
    }

    static class HeaderCapture implements ServerInterceptor {
        volatile Set<String> names

        @Override
        <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            names = new HashSet<>(headers.keys())
            next.startCall(call, headers)
        }
    }
}
