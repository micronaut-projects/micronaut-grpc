package io.micronaut.grpc.client.circuitbreaker

import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.Context
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.micronaut.context.ApplicationContext
import io.micronaut.retry.CircuitState
import spock.lang.AutoCleanup
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class GrpcCircuitBreakerInterceptorSpec extends Specification {

    static final MethodDescriptor<String, String> METHOD = MethodDescriptor.<String, String> newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName(MethodDescriptor.generateFullMethodName('test.Breaker', 'Call'))
            .setRequestMarshaller(new StringMarshaller())
            .setResponseMarshaller(new StringMarshaller())
            .build()

    static final Executor DIRECT = { Runnable r -> r.run() } as Executor

    @AutoCleanup
    ApplicationContext context = ApplicationContext.run([
            'grpc.channels.unit.circuit-breaker.enabled'          : true,
            'grpc.channels.unit.circuit-breaker.failure-threshold': 1,
            'grpc.channels.unit.circuit-breaker.reset-timeout'    : '20s',
    ])

    GrpcCircuitBreakerRegistry registry = context.getBean(GrpcCircuitBreakerRegistry)
    ClientInterceptor interceptor = registry.findInterceptor('unit').get()
    Channel next = Mock()

    void "the downstream call is created only when an admitted call starts, and never for a rejected call"() {
        given:
        RecordingListener first = new RecordingListener()
        RecordingListener second = new RecordingListener()

        when: 'a call is created'
        ClientCall<String, String> call = interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next)

        then: 'nothing reaches the channel yet, and the call is not ready'
        0 * next.newCall(*_)
        !call.isReady()

        when: 'it starts and the server is unavailable'
        call.start(first, new Metadata())

        then:
        1 * next.newCall(METHOD, _) >> new ClosingCall(Status.UNAVAILABLE)
        first.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        registry.currentState('unit').get() == CircuitState.OPEN

        when: 'another call starts while the circuit is open'
        ClientCall<String, String> rejected = interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next)
        rejected.start(second, new Metadata())
        rejected.request(1)
        rejected.sendMessage('ignored')
        rejected.halfClose()

        then: 'it fails fast without creating a downstream call'
        0 * next.newCall(*_)
        second.status.get(5, TimeUnit.SECONDS).description.contains('is open')
    }

    void "a rejected call without its own executor is closed on the I/O executor"() {
        given:
        RecordingListener listener = new RecordingListener()

        when: 'a failure opens the circuit, then a call without an executor starts'
        interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next)
                .start(new RecordingListener(), new Metadata())
        interceptor.interceptCall(METHOD, CallOptions.DEFAULT, next).start(listener, new Metadata())

        then:
        1 * next.newCall(*_) >> new ClosingCall(Status.UNAVAILABLE)
        listener.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        listener.thread != Thread.currentThread()
        listener.thread.name.contains('io-executor')
    }

    void "a rejected call is closed in the gRPC context it was created in"() {
        given:
        Context.Key<String> key = Context.key('request-value')
        RecordingListener listener = new RecordingListener(key)
        openCircuit(interceptor)

        when: 'a call created under a gRPC context is rejected and closed on the I/O executor'
        Context.current().withValue(key, 'from-caller').run {
            interceptor.interceptCall(METHOD, CallOptions.DEFAULT, next).start(listener, new Metadata())
        }

        then:
        0 * next.newCall(*_)
        listener.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        listener.thread != Thread.currentThread()
        listener.contextValue == 'from-caller'
    }

    void "a rejected call without its own executor is closed on the executor configured for the channel"() {
        given:
        ApplicationContext ctx = ApplicationContext.run(channelExecutorConfig())
        ClientInterceptor named = ctx.getBean(GrpcCircuitBreakerRegistry).findInterceptor('named').get()
        RecordingListener listener = new RecordingListener()
        openCircuit(named)

        when:
        named.interceptCall(METHOD, CallOptions.DEFAULT, next).start(listener, new Metadata())

        then:
        0 * next.newCall(*_)
        listener.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        listener.thread.name.contains('breaker-callbacks')

        cleanup:
        ctx.close()
    }

    void "the executor of the call takes precedence over the executor configured for the channel"() {
        given:
        ApplicationContext ctx = ApplicationContext.run(channelExecutorConfig())
        ClientInterceptor named = ctx.getBean(GrpcCircuitBreakerRegistry).findInterceptor('named').get()
        RecordingListener listener = new RecordingListener()
        Executor perCall = { Runnable r -> new Thread(r, 'per-call').start() } as Executor
        openCircuit(named)

        when:
        named.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(perCall), next).start(listener, new Metadata())

        then:
        0 * next.newCall(*_)
        listener.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
        listener.thread.name == 'per-call'

        cleanup:
        ctx.close()
    }

    void "a call cancelled before it starts is closed as cancelled without reaching the channel"() {
        given:
        RecordingListener listener = new RecordingListener()
        ClientCall<String, String> call = interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next)

        when:
        call.cancel('not needed', null)
        call.start(listener, new Metadata())

        then:
        0 * next.newCall(*_)
        listener.status.get(5, TimeUnit.SECONDS).code == Status.Code.CANCELLED
        listener.status.get().description == 'not needed'
    }

    void "a cancellation that arrives while the downstream call is being created is delivered once it has started"() {
        given:
        CountDownLatch creating = new CountDownLatch(1)
        CountDownLatch cancelled = new CountDownLatch(1)
        List<String> events = new CopyOnWriteArrayList<>()
        ClientCall<String, String> downstream = Stub() {
            start(_, _) >> { events.add('start') }
            cancel(_, _) >> { String message, Throwable cause -> events.add('cancel ' + message) }
        }
        next.newCall(*_) >> {
            creating.countDown()
            assert cancelled.await(5, TimeUnit.SECONDS)
            downstream
        }
        ClientCall<String, String> call = interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next)

        when:
        Thread starter = Thread.start { call.start(new RecordingListener(), new Metadata()) }
        assert creating.await(5, TimeUnit.SECONDS)
        call.cancel('too late', null)
        cancelled.countDown()
        starter.join(5000)

        then: 'the call is never cancelled before it has started, which gRPC does not allow'
        !starter.alive
        events == ['start', 'cancel too late']
    }

    void "a trial call that fails to start in #phase lets the next trial through"() {
        given:
        ApplicationContext ctx = ApplicationContext.run([
                'grpc.channels.recovering.circuit-breaker.enabled'          : true,
                'grpc.channels.recovering.circuit-breaker.failure-threshold': 1,
                'grpc.channels.recovering.circuit-breaker.reset-timeout'    : '50ms',
        ])
        GrpcCircuitBreakerRegistry recovering = ctx.getBean(GrpcCircuitBreakerRegistry)
        ClientInterceptor breaker = recovering.findInterceptor('recovering').get()
        RecordingListener listener = new RecordingListener()
        openCircuit(breaker)
        new PollingConditions(timeout: 5).eventually {
            assert recovering.currentState('recovering').get() == CircuitState.HALF_OPEN
        }
        Channel broken = Stub()
        if (phase == 'newCall') {
            broken.newCall(*_) >> { throw new IllegalStateException('broken') }
        } else {
            ClientCall<String, String> failing = Stub() {
                start(_, _) >> { throw new IllegalStateException('broken') }
            }
            broken.newCall(*_) >> failing
        }

        when: 'the trial call fails to start'
        breaker.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), broken).start(new RecordingListener(), new Metadata())

        then:
        IllegalStateException e = thrown()
        e.message == 'broken'

        when: 'the next call succeeds'
        breaker.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), next).start(listener, new Metadata())

        then: 'it was let through and closed the circuit'
        1 * next.newCall(METHOD, _) >> new ClosingCall(Status.OK)
        listener.status.get(5, TimeUnit.SECONDS).ok
        recovering.currentState('recovering').get() == CircuitState.CLOSED

        cleanup:
        ctx.close()

        where:
        phase << ['newCall', 'start']
    }

    void "registering the interceptor twice guards each call once"() {
        given:
        RecordingListener listener = new RecordingListener()
        Channel twice = new Channel() {
            @Override
            <ReqT, RespT> ClientCall<ReqT, RespT> newCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions) {
                interceptor.interceptCall(method, callOptions, next)
            }

            @Override
            String authority() {
                'test'
            }
        }

        when:
        ClientCall<String, String> call = interceptor.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), twice)
        call.start(listener, new Metadata())

        then: 'the inner registration passes the call straight to the channel'
        1 * next.newCall(METHOD, _) >> new ClosingCall(Status.OK)
        listener.status.get(5, TimeUnit.SECONDS).ok
    }

    /**
     * Opens the circuit of an interceptor configured with a failure threshold of 1.
     */
    private void openCircuit(ClientInterceptor target) {
        Channel failing = Stub()
        failing.newCall(*_) >> new ClosingCall(Status.UNAVAILABLE)
        RecordingListener failed = new RecordingListener()
        target.interceptCall(METHOD, CallOptions.DEFAULT.withExecutor(DIRECT), failing).start(failed, new Metadata())
        assert failed.status.get(5, TimeUnit.SECONDS).code == Status.Code.UNAVAILABLE
    }

    private static Map<String, Object> channelExecutorConfig() {
        [
                'micronaut.executors.breaker-callbacks.type'           : 'fixed',
                'micronaut.executors.breaker-callbacks.n-threads'      : 1,
                'grpc.channels.named.executor'                         : 'breaker-callbacks',
                'grpc.channels.named.circuit-breaker.enabled'          : true,
                'grpc.channels.named.circuit-breaker.failure-threshold': 1,
                'grpc.channels.named.circuit-breaker.reset-timeout'    : '20s',
        ]
    }

    static class RecordingListener extends ClientCall.Listener<String> {
        final CompletableFuture<Status> status = new CompletableFuture<>()
        final Context.Key<String> key
        volatile Thread thread
        volatile String contextValue

        RecordingListener(Context.Key<String> key = null) {
            this.key = key
        }

        @Override
        void onClose(Status s, Metadata trailers) {
            thread = Thread.currentThread()
            contextValue = key?.get()
            status.complete(s)
        }
    }

    /**
     * A downstream call that closes with the given status as soon as it starts.
     */
    static class ClosingCall extends ClientCall<String, String> {
        final Status status

        ClosingCall(Status status) {
            this.status = status
        }

        @Override
        void start(ClientCall.Listener<String> listener, Metadata headers) {
            listener.onClose(status, new Metadata())
        }

        @Override
        void request(int numMessages) {
            // Nothing to do: the call is already closed.
        }

        @Override
        void cancel(String message, Throwable cause) {
            // Nothing to do: the call is already closed.
        }

        @Override
        void halfClose() {
            // Nothing to do: the call is already closed.
        }

        @Override
        void sendMessage(String message) {
            // Nothing to do: the call is already closed.
        }
    }

    static class StringMarshaller implements MethodDescriptor.Marshaller<String> {
        @Override
        InputStream stream(String value) {
            new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8))
        }

        @Override
        String parse(InputStream stream) {
            new String(stream.readAllBytes(), StandardCharsets.UTF_8)
        }
    }
}
