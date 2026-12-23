package io.micronaut.grpc.channels

import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.examples.helloworld.GreeterGrpc
import io.grpc.examples.helloworld.HelloReply
import io.grpc.examples.helloworld.HelloRequest
import io.grpc.netty.NettyChannelBuilder
import spock.lang.AutoCleanup
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DevelopmentGrpcChannelSpec extends Specification {

    // nothing listens there: the channel never connects
    @AutoCleanup('shutdownNow')
    ManagedChannel kept = NettyChannelBuilder.forAddress('localhost', 1).usePlaintext().build()
    @AutoCleanup('shutdownNow')
    ExecutorService generation = Executors.newSingleThreadExecutor()
    @AutoCleanup('shutdownNow')
    ExecutorService dispatcher = Executors.newCachedThreadPool()
    DevelopmentGrpcChannel channel = new DevelopmentGrpcChannel(kept, generation, dispatcher)

    void "a blocking call of a state watcher is refused while it occupies the only thread of the running executor"() {
        given:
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
    }

    void "the channel is the kept one until the generation ends"() {
        given:
        AtomicInteger changes = new AtomicInteger()
        CompletableFuture<Void> changed = new CompletableFuture<>()

        expect:
        channel.authority() == kept.authority()
        channel.getState(false) == ConnectivityState.IDLE
        !channel.shutdown
        !channel.terminated
        !channel.awaitTermination(10, TimeUnit.MILLISECONDS)
        !channel.awaitTermination(Long.MIN_VALUE, TimeUnit.NANOSECONDS)

        when:
        channel.resetConnectBackoff()
        channel.enterIdle()
        channel.notifyWhenStateChanged(ConnectivityState.IDLE, {
            changes.incrementAndGet()
            changed.complete(null)
        })
        channel.shutdown()
        changed.get(10, TimeUnit.SECONDS)

        then:
        kept.shutdown
        channel.shutdown
        channel.awaitTermination(10, TimeUnit.SECONDS)
        channel.terminated

        when: 'the generation ends once the watcher was told'
        channel.end()
        generation.submit({ }).get(10, TimeUnit.SECONDS)

        then: 'it is not told again'
        changes.get() == 1
    }

    void "the generation can shut the kept channel down at once until it ends"() {
        when:
        channel.shutdownNow()

        then:
        kept.shutdown
        channel.awaitTermination(10, TimeUnit.SECONDS)
    }

    void "a stopped generation leaves the kept channel as it is"() {
        given:
        List<String> told = Collections.synchronizedList([])
        channel.end()

        when:
        channel.shutdown()
        channel.shutdownNow()
        channel.resetConnectBackoff()
        channel.enterIdle()
        channel.notifyWhenStateChanged(ConnectivityState.IDLE, { told << 'from idle' })
        channel.notifyWhenStateChanged(ConnectivityState.SHUTDOWN, { told << 'from shutdown' })
        generation.submit({ }).get(10, TimeUnit.SECONDS)

        then: 'the channel is shut down for the generation alone'
        channel.shutdown
        channel.terminated
        channel.awaitTermination(0, TimeUnit.SECONDS)
        channel.getState(true) == ConnectivityState.SHUTDOWN
        !kept.shutdown
        kept.getState(false) == ConnectivityState.IDLE

        and: 'a watcher is told, unless it waits for a change from the last state'
        told == ['from idle']
    }

    void "a generation whose executor is shut down can end"() {
        given:
        AtomicInteger changes = new AtomicInteger()
        channel.notifyWhenStateChanged(ConnectivityState.IDLE, { changes.incrementAndGet() })
        generation.shutdown()

        when:
        channel.end()

        then:
        noExceptionThrown()
        channel.shutdown
        changes.get() == 0
    }

    void "a refused call closes even if its own executor rejects it"() {
        given:
        RecordingListener listener = new RecordingListener()
        AtomicInteger rejections = new AtomicInteger()
        channel.end()

        when:
        ClientCall<HelloRequest, HelloReply> call = newCall(CallOptions.DEFAULT.withExecutor({
            rejections.incrementAndGet()
            throw new RejectedExecutionException()
        }))
        call.start(listener, new Metadata())
        call.request(1)
        call.sendMessage(HelloRequest.defaultInstance)
        call.halfClose()
        call.cancel('no longer needed', null)

        then: 'it is closed without the executor, which was tried first'
        listener.closed.get(10, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        rejections.get() == 1
    }

    void "a refused call throws once the #stopped is shut down"() {
        given:
        channel.end()
        (stopped == 'generation' ? generation : dispatcher).shutdown()

        when:
        newCall(CallOptions.DEFAULT).start(new RecordingListener(), new Metadata())

        then:
        StatusRuntimeException e = thrown()
        e.status.code == Status.Code.UNAVAILABLE

        where:
        stopped << ['generation', 'dispatcher']
    }

    void "a call left open is cancelled when the wait for it is over, interrupted: #interrupted"() {
        given: 'a call that waits for a connection, whose listener fails when it closes'
        RecordingListener listener = new RecordingListener(failure: new IllegalStateException('stopped'))
        ClientCall<HelloRequest, HelloReply> call = newCall(CallOptions.DEFAULT.withWaitForReady())
        call.start(listener, new Metadata())
        channel.end()

        expect: 'the channel is not terminated as long as the call is open'
        !channel.terminated
        !channel.awaitTermination(10, TimeUnit.MILLISECONDS)

        when:
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
        DevelopmentGrpcChannel.drain([channel], System.nanoTime() + (interrupted ? TimeUnit.MINUTES.toNanos(1) : 0))

        then: 'the interruption is kept for the caller'
        Thread.interrupted() == interrupted
        listener.closed.get(10, TimeUnit.SECONDS).code == Status.Code.CANCELLED
        channel.awaitTermination(10, TimeUnit.SECONDS)
        channel.terminated
        !kept.shutdown

        where:
        interrupted << [false, true]
    }

    private ClientCall<HelloRequest, HelloReply> newCall(CallOptions options) {
        channel.newCall(GreeterGrpc.sayHelloMethod, options)
    }

    static class RecordingListener extends ClientCall.Listener<HelloReply> {
        final CompletableFuture<Status> closed = new CompletableFuture<>()
        RuntimeException failure

        @Override
        void onClose(Status status, Metadata trailers) {
            closed.complete(status)
            if (failure != null) {
                throw failure
            }
        }
    }
}
