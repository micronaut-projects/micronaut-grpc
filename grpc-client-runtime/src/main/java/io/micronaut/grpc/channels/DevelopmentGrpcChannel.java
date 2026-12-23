/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.grpc.channels;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What one generation of the application is given of a channel kept across restarts in development mode. Its calls run
 * on the kept channel until the generation stops. It then behaves as a channel that is shut down, while the kept one
 * stays open: the calls still open are cancelled, and any other is closed as unavailable, whenever the generation tries to, such
 * as from a listener that opens its stream again when it closes. An open call would otherwise keep calling the
 * listener of the stopped generation, and keep that generation reachable, for as long as the kept channel lives.
 *
 * @author graemerocher
 * @since 5.3.0
 */
final class DevelopmentGrpcChannel extends ManagedChannel {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentGrpcChannel.class);
    private static final String STOPPED = "The application restarted";

    /**
     * How often a wait for the termination of the channel looks whether the generation ended.
     */
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    /**
     * How long the listeners of cancelled calls are waited for.
     */
    private static final long CLOSE_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final ManagedChannel kept;
    /**
     * The executor of the generation.
     */
    private final ExecutorService executor;
    /**
     * Runs what must not wait for a thread of the generation.
     */
    private final Executor dispatcher;
    private final Object lock = new Object();
    /**
     * Held to shut the kept channel down, and to end the generation, which can no longer do so from then on. Not the
     * other lock: a shutdown may run callbacks of the application.
     */
    private final Object shutdownLock = new Object();
    /**
     * The calls started and not closed yet, guarded by the lock.
     */
    private final Set<Call<?, ?>> open = new HashSet<>();
    /**
     * The callbacks the kept channel holds until its state changes, guarded by the lock.
     */
    private final Set<StateCallback> callbacks = new HashSet<>();
    /**
     * Whether the generation stops, written with both locks held.
     */
    private volatile boolean ended;

    /**
     * @param kept The kept channel
     * @param executor The executor of the generation
     * @param dispatcher Hands the calls the generation is refused over to be closed, on threads that are not those of
     *                   the generation
     */
    DevelopmentGrpcChannel(ManagedChannel kept, ExecutorService executor, Executor dispatcher) {
        this.kept = kept;
        this.executor = executor;
        this.dispatcher = dispatcher;
    }

    /**
     * Refuses the calls the generation starts from now on, and tells those that watch the state of the channel that it
     * is shut down.
     */
    void end() {
        List<StateCallback> watching;
        synchronized (shutdownLock) {
            synchronized (lock) {
                ended = true;
                watching = List.copyOf(callbacks);
                callbacks.clear();
            }
        }
        // outside the locks, on the executor a channel runs these callbacks on
        for (StateCallback callback : watching) {
            try {
                callback.shutDown(executor);
            } catch (RejectedExecutionException e) {
                LOG.debug("The executor of the stopped generation runs no more callbacks", e);
            }
        }
    }

    /**
     * Waits for the open calls of the channels of a generation, and cancels those still open at the deadline. The
     * listeners of the cancelled calls are given some time to handle it, while the executor of the generation still
     * runs.
     *
     * @param channels The channels, all of which {@link #end() ended}
     * @param deadline The deadline, as {@link System#nanoTime()} tells the time
     */
    static void drain(List<DevelopmentGrpcChannel> channels, long deadline) {
        try {
            if (awaitCalls(channels, deadline)) {
                return;
            }
        } catch (InterruptedException e) {
            channels.forEach(DevelopmentGrpcChannel::cancelCalls);
            Thread.currentThread().interrupt();
            return;
        }
        channels.forEach(DevelopmentGrpcChannel::cancelCalls);
        try {
            awaitCalls(channels, System.nanoTime() + CLOSE_NANOS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean awaitCalls(List<DevelopmentGrpcChannel> channels, long deadline) throws InterruptedException {
        boolean closed = true;
        for (DevelopmentGrpcChannel channel : channels) {
            closed &= channel.awaitCalls(deadline);
        }
        return closed;
    }

    private void cancelCalls() {
        List<Call<?, ?>> remaining;
        synchronized (lock) {
            remaining = List.copyOf(open);
        }
        if (!remaining.isEmpty()) {
            LOG.debug("Cancelling {} gRPC call(s) the stopping generation left open on a channel kept across the restart", remaining.size());
        }
        remaining.forEach(Call::retire);
    }

    private boolean awaitCalls(long deadline) throws InterruptedException {
        synchronized (lock) {
            long left = deadline - System.nanoTime();
            while (!open.isEmpty() && left > 0) {
                TimeUnit.NANOSECONDS.timedWait(lock, left);
                left = deadline - System.nanoTime();
            }
            return open.isEmpty();
        }
    }

    @Override
    public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions callOptions) {
        Executor callExecutor = callOptions.getExecutor();
        return new Call<>(kept.newCall(method, callOptions), callExecutor == null ? executor : callExecutor);
    }

    @Override
    public String authority() {
        return kept.authority();
    }

    @Override
    public ManagedChannel shutdown() {
        synchronized (shutdownLock) {
            if (!ended) {
                kept.shutdown();
            }
        }
        return this;
    }

    @Override
    public ManagedChannel shutdownNow() {
        synchronized (shutdownLock) {
            if (!ended) {
                kept.shutdownNow();
            }
        }
        return this;
    }

    @Override
    public boolean isShutdown() {
        return ended || kept.isShutdown();
    }

    @Override
    public boolean isTerminated() {
        if (!ended) {
            return kept.isTerminated();
        }
        synchronized (lock) {
            return open.isEmpty();
        }
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        // half the range at most: a deadline further away would overflow, and seem to have passed
        long deadline = System.nanoTime() + Math.max(0, Math.min(unit.toNanos(timeout), Long.MAX_VALUE / 2));
        while (!ended) {
            // waits on the kept channel, which stays open as the generation ends, a little at a time
            long left = deadline - System.nanoTime();
            if (kept.awaitTermination(Math.max(0, Math.min(left, POLL_NANOS)), TimeUnit.NANOSECONDS)) {
                return true;
            }
            if (left <= 0) {
                return false;
            }
        }
        return awaitCalls(deadline);
    }

    @Override
    public ConnectivityState getState(boolean requestConnection) {
        return ended ? ConnectivityState.SHUTDOWN : kept.getState(requestConnection);
    }

    @Override
    public void notifyWhenStateChanged(ConnectivityState source, Runnable callback) {
        StateCallback registered = new StateCallback(this, source, callback);
        boolean added;
        synchronized (lock) {
            added = !ended && callbacks.add(registered);
        }
        if (added) {
            // already told, and so not run again, should the generation end meanwhile
            kept.notifyWhenStateChanged(source, registered);
        } else {
            registered.shutDown(executor);
        }
    }

    private void told(StateCallback callback) {
        synchronized (lock) {
            callbacks.remove(callback);
        }
    }

    @Override
    public void resetConnectBackoff() {
        if (!ended) {
            kept.resetConnectBackoff();
        }
    }

    @Override
    public void enterIdle() {
        if (!ended) {
            kept.enterIdle();
        }
    }

    /**
     * A callback of the generation, run once. The kept channel holds it until its state changes, which may be long
     * after the generation stopped: once run, it refers to nothing of the generation, nor to its channel.
     */
    private static final class StateCallback implements Runnable {
        private final ConnectivityState source;
        private final AtomicReference<@Nullable Registration> registration;

        StateCallback(DevelopmentGrpcChannel channel, ConnectivityState source, Runnable callback) {
            this.source = source;
            this.registration = new AtomicReference<>(new Registration(channel, callback));
        }

        /**
         * Runs the callback for the change to {@link ConnectivityState#SHUTDOWN}, the last one, unless it waits for
         * a change from there.
         */
        void shutDown(Executor executor) {
            Registration registered = registration.getAndSet(null);
            if (registered != null && source != ConnectivityState.SHUTDOWN) {
                executor.execute(registered.callback());
            }
        }

        @Override
        public void run() {
            Registration registered = registration.getAndSet(null);
            if (registered != null) {
                registered.channel().told(this);
                registered.callback().run();
            }
        }

        private record Registration(DevelopmentGrpcChannel channel, Runnable callback) {
        }
    }

    /**
     * A call, open from its start until its listener is told that it closed.
     *
     * @param <Q> The request type
     * @param <R> The response type
     */
    private final class Call<Q, R> extends ForwardingClientCall<Q, R> {
        private final Executor callExecutor;
        /**
         * The call on the kept channel, or the one that stands for it once refused.
         */
        private final AtomicReference<ClientCall<Q, R>> delegate;
        private boolean started;
        private volatile boolean retired;

        Call(ClientCall<Q, R> delegate, Executor callExecutor) {
            this.delegate = new AtomicReference<>(delegate);
            this.callExecutor = callExecutor;
        }

        @Override
        protected ClientCall<Q, R> delegate() {
            return delegate.get();
        }

        @Override
        public void start(Listener<R> responseListener, Metadata headers) {
            boolean refused;
            synchronized (lock) {
                refused = ended;
                if (!refused) {
                    open.add(this);
                }
            }
            if (refused) {
                ClientCall<Q, R> refusedCall = new RefusedCall<>(executor, dispatcher, callExecutor);
                delegate.set(refusedCall);
                refusedCall.start(responseListener, headers);
                return;
            }
            try {
                super.start(new CallListener<>(responseListener, this), headers);
            } catch (RuntimeException | Error e) {
                closed();
                throw e;
            }
            boolean cancel;
            synchronized (lock) {
                started = true;
                cancel = retired;
            }
            if (cancel) {
                cancelRetired();
            }
        }

        /**
         * Cancels the call, once it started: a call may only be cancelled from another thread from then on.
         */
        void retire() {
            boolean cancel;
            synchronized (lock) {
                retired = true;
                cancel = started;
            }
            if (cancel) {
                cancelRetired();
            }
        }

        private void cancelRetired() {
            try {
                delegate().cancel(STOPPED, null);
            } catch (RuntimeException e) {
                LOG.debug("Cannot cancel a gRPC call of the stopping generation", e);
            }
        }

        void closed() {
            synchronized (lock) {
                open.remove(this);
                lock.notifyAll();
            }
        }
    }

    /**
     * A call a stopped generation starts, which closes at once.
     *
     * @param <Q> The request type
     * @param <R> The response type
     */
    private static final class RefusedCall<Q, R> extends ClientCall<Q, R> {
        private final ExecutorService generationExecutor;
        private final Executor dispatcher;
        private final Executor callExecutor;

        RefusedCall(ExecutorService generationExecutor, Executor dispatcher, Executor callExecutor) {
            this.generationExecutor = generationExecutor;
            this.dispatcher = dispatcher;
            this.callExecutor = callExecutor;
        }

        /**
         * Closes the call on its executor, as a channel that is shut down does, while the generation stops. It is
         * handed over by the dispatcher, so that a listener that starts a call each time one closes is never called
         * from within itself, whatever the executor of the call, and so that a call that blocks a thread of the
         * generation until it closes does not wait for that thread. Once the executor of the generation is shut down,
         * this throws: such a listener would otherwise go on without end, in a process that outlives its generation.
         */
        @Override
        public void start(Listener<R> responseListener, Metadata headers) {
            Status status = Status.UNAVAILABLE.withDescription(STOPPED);
            if (generationExecutor.isShutdown()) {
                throw status.asRuntimeException();
            }
            AtomicBoolean told = new AtomicBoolean();
            Runnable close = () -> {
                if (told.compareAndSet(false, true)) {
                    close(responseListener, status);
                }
            };
            try {
                dispatcher.execute(() -> {
                    try {
                        callExecutor.execute(close);
                    } catch (RejectedExecutionException e) {
                        // told here, unless it is the listener that threw
                        close.run();
                    }
                });
            } catch (RejectedExecutionException e) {
                throw status.withCause(e).asRuntimeException();
            }
        }

        private void close(Listener<R> responseListener, Status status) {
            try {
                responseListener.onClose(status, new Metadata());
            } catch (RuntimeException e) {
                if (!generationExecutor.isShutdown()) {
                    throw e;
                }
                // such as another call it starts, now that this throws
                LOG.debug("The listener of a refused gRPC call of the stopped generation failed", e);
            }
        }

        @Override
        public void request(int numMessages) {
            // closed
        }

        @Override
        public void cancel(@Nullable String message, @Nullable Throwable cause) {
            // closed
        }

        @Override
        public void halfClose() {
            // closed
        }

        @Override
        public void sendMessage(Q message) {
            // closed
        }
    }

    /**
     * The listener of a call, told nothing more once the generation of the call stopped but that the call closed.
     *
     * @param <R> The response type
     */
    private static final class CallListener<R> extends ForwardingClientCallListener.SimpleForwardingClientCallListener<R> {
        private final DevelopmentGrpcChannel.Call<?, R> call;

        CallListener(ClientCall.Listener<R> delegate, DevelopmentGrpcChannel.Call<?, R> call) {
            super(delegate);
            this.call = call;
        }

        @Override
        public void onHeaders(Metadata headers) {
            if (!call.retired) {
                super.onHeaders(headers);
            }
        }

        @Override
        public void onMessage(R message) {
            if (!call.retired) {
                super.onMessage(message);
            }
        }

        @Override
        public void onReady() {
            if (!call.retired) {
                super.onReady();
            }
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
            try {
                super.onClose(status, trailers);
            } catch (RuntimeException e) {
                if (!call.retired) {
                    throw e;
                }
                // such as a call it opens in place of the cancelled one, with the executor of the generation shut down
                LOG.debug("The listener of a gRPC call of the stopped generation failed", e);
            } finally {
                call.closed();
            }
        }
    }
}
