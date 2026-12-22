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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What one generation of the application is given of a channel kept across restarts in development mode. Its calls run
 * on the kept channel until the generation stops. It then behaves as a channel that is shut down, while the kept one
 * stays open: the calls still open are cancelled, and no other can be started, whenever the generation tries to, such
 * as from a listener that opens its stream again when it closes. An open call would otherwise keep calling the
 * listener of the stopped generation, and keep that generation reachable, for as long as the kept channel lives.
 *
 * @author graemerocher
 * @since 5.3.0
 */
final class DevelopmentGrpcChannel extends ManagedChannel {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentGrpcChannel.class);
    private static final String STOPPED = "The application restarted";

    private final ManagedChannel kept;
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
     */
    DevelopmentGrpcChannel(ManagedChannel kept) {
        this.kept = kept;
    }

    /**
     * Refuses the calls the generation starts from now on, and forgets the callbacks it registered.
     */
    void end() {
        synchronized (shutdownLock) {
            synchronized (lock) {
                ended = true;
                callbacks.forEach(StateCallback::forget);
                callbacks.clear();
            }
        }
    }

    /**
     * Waits for the open calls, and cancels those still open at the deadline.
     *
     * @param deadline The deadline, as {@link System#nanoTime()} tells the time
     */
    void drain(long deadline) {
        try {
            awaitCalls(deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
        return new Call<>(kept.newCall(method, callOptions));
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
        return ended ? awaitCalls(System.nanoTime() + Math.min(unit.toNanos(timeout), Long.MAX_VALUE / 2)) : kept.awaitTermination(timeout, unit);
    }

    @Override
    public ConnectivityState getState(boolean requestConnection) {
        return ended ? ConnectivityState.SHUTDOWN : kept.getState(requestConnection);
    }

    @Override
    public void notifyWhenStateChanged(ConnectivityState source, Runnable callback) {
        StateCallback registered = new StateCallback(callback);
        boolean added;
        synchronized (lock) {
            added = !ended && callbacks.add(registered);
        }
        if (added) {
            // forgotten, and so not run, should the generation end meanwhile
            kept.notifyWhenStateChanged(source, registered);
        } else if (source != ConnectivityState.SHUTDOWN) {
            callback.run();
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
     * A callback of the generation, which the kept channel no longer holds once the generation stops.
     */
    private final class StateCallback implements Runnable {
        private final AtomicReference<@Nullable Runnable> callback;

        StateCallback(Runnable callback) {
            this.callback = new AtomicReference<>(callback);
        }

        void forget() {
            callback.set(null);
        }

        @Override
        public void run() {
            synchronized (lock) {
                callbacks.remove(this);
            }
            Runnable registered = callback.getAndSet(null);
            if (registered != null) {
                registered.run();
            }
        }
    }

    /**
     * A call, open from its start until its listener is told that it closed.
     *
     * @param <Q> The request type
     * @param <R> The response type
     */
    private final class Call<Q, R> extends ForwardingClientCall.SimpleForwardingClientCall<Q, R> {
        private boolean started;
        private volatile boolean retired;

        Call(ClientCall<Q, R> delegate) {
            super(delegate);
        }

        @Override
        public void start(Listener<R> responseListener, Metadata headers) {
            synchronized (lock) {
                if (ended) {
                    // thrown rather than told to the listener, which could start another call from there, without end
                    throw Status.UNAVAILABLE.withDescription(STOPPED).asRuntimeException();
                }
                open.add(this);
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
                // such as the refusal of the call it opens in place of the cancelled one
                LOG.debug("The listener of a gRPC call of the stopped generation failed", e);
            } finally {
                call.closed();
            }
        }
    }
}
