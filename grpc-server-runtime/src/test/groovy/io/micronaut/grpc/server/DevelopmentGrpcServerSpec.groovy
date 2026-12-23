package io.micronaut.grpc.server

import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerMethodDefinition
import io.grpc.Status
import io.grpc.examples.helloworld.GreeterGrpc
import io.micronaut.context.reload.RequestAdmission
import spock.lang.AutoCleanup
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DevelopmentGrpcServerSpec extends Specification {

    private static final String METHOD = GreeterGrpc.sayHelloMethod.fullMethodName

    Admission admission = new Admission()
    @AutoCleanup
    DevelopmentGrpcServer server = new DevelopmentGrpcServer(admission)

    void setup() {
        // the generation the changes being applied are about to replace
        server.activate(new DevelopmentGrpcServer.Generation([new GreeterGrpc.GreeterImplBase() { }.bindService()], [], { it.run() }))
    }

    void "a call whose wait for admission is interrupted is not served by the outgoing generation"() {
        given:
        admission.hold = Duration.ofMinutes(1)

        when:
        Thread.currentThread().interrupt()
        ServerMethodDefinition<?, ?> method = server.registry.lookupMethod(METHOD, null)

        then: 'the interruption is kept for the caller'
        Thread.interrupted()
        closed(method).code == Status.Code.UNAVAILABLE
    }

    void "a call held for longer than the hold timeout is not served by the outgoing generation"() {
        given:
        admission.hold = Duration.ofMillis(10)

        expect:
        closed(server.registry.lookupMethod(METHOD, null)).code == Status.Code.UNAVAILABLE
    }

    void "a held call is served once admitted"() {
        given:
        admission.hold = Duration.ofMinutes(1)

        when: 'a call arrives while admission is closed'
        CompletableFuture<ServerMethodDefinition<?, ?>> method = CompletableFuture.supplyAsync { server.registry.lookupMethod(METHOD, null) }

        then: 'it waits'
        admission.waiting.await(10, TimeUnit.SECONDS)
        !method.done

        when:
        admission.granted.complete(null)

        then:
        method.get(10, TimeUnit.SECONDS).methodDescriptor == GreeterGrpc.sayHelloMethod
    }

    /**
     * How the call of a method that is not one of the generation is closed.
     */
    private static Status closed(ServerMethodDefinition<?, ?> method) {
        assert method.methodDescriptor.type == MethodDescriptor.MethodType.UNKNOWN
        RecordingCall call = new RecordingCall(method.methodDescriptor)
        method.serverCallHandler.startCall(call, new Metadata())
        return call.status
    }

    static class Admission implements RequestAdmission {
        final CompletableFuture<Void> granted = new CompletableFuture<>()
        final CountDownLatch waiting = new CountDownLatch(1)
        Duration hold = Duration.ZERO

        @Override
        boolean isAdmitted() {
            granted.done
        }

        @Override
        CompletionStage<Void> whenAdmitted() {
            waiting.countDown()
            granted
        }

        @Override
        Duration holdTimeout() {
            hold
        }

        @Override
        Duration drainTimeout() {
            Duration.ZERO
        }
    }

    static class RecordingCall extends ServerCall<Object, Object> {
        final MethodDescriptor<Object, Object> methodDescriptor
        Status status

        RecordingCall(MethodDescriptor methodDescriptor) {
            this.methodDescriptor = methodDescriptor
        }

        @Override
        void close(Status status, Metadata trailers) {
            this.status = status
        }

        @Override
        void request(int numMessages) {
        }

        @Override
        void sendHeaders(Metadata headers) {
        }

        @Override
        void sendMessage(Object message) {
        }

        @Override
        boolean isCancelled() {
            false
        }
    }
}
