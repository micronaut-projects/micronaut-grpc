package io.micronaut.grpc.channels

import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.examples.helloworld.GreeterGrpc
import io.grpc.examples.helloworld.HelloRequest
import io.grpc.netty.NettyChannelBuilder
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DevelopmentGrpcChannelSpec extends Specification {

    void "a blocking call of a state watcher is refused while it occupies the only thread of the running executor"() {
        given: 'a channel that never connects, and a generation with a single thread'
        ManagedChannel kept = NettyChannelBuilder.forAddress('localhost', 1).usePlaintext().build()
        ExecutorService generation = Executors.newSingleThreadExecutor()
        ExecutorService dispatcher = Executors.newCachedThreadPool()
        DevelopmentGrpcChannel channel = new DevelopmentGrpcChannel(kept, generation, dispatcher)
        CompletableFuture<Status.Code> refused = new CompletableFuture<>()
        channel.notifyWhenStateChanged(ConnectivityState.IDLE, {
            try {
                GreeterGrpc.newBlockingStub(channel).sayHello(HelloRequest.newBuilder().setName('blocking').build())
                refused.complete(Status.Code.OK)
            } catch (StatusRuntimeException e) {
                refused.complete(e.status.code)
            }
        })

        when: 'the generation ends, with its executor still running'
        channel.end()

        then: 'the call closes, rather than waiting for the thread it blocks'
        refused.get(10, TimeUnit.SECONDS) == Status.Code.UNAVAILABLE
        !generation.shutdown
        !kept.shutdown

        cleanup:
        generation?.shutdownNow()
        dispatcher?.shutdownNow()
        kept?.shutdownNow()
    }
}
