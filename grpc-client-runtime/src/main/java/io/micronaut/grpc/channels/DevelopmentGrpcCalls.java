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
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Follows the calls made on the channels kept across restarts in development mode, so that those a generation leaves
 * open as it stops, such as a stream to another server, are cancelled: they would otherwise keep calling the listener
 * of the stopped generation, and keep that generation reachable, for as long as the kept channel lives. It is applied
 * to those channels only.
 *
 * @author graemerocher
 * @since 5.3.0
 */
final class DevelopmentGrpcCalls implements ClientInterceptor {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentGrpcCalls.class);

    private final Object lock = new Object();
    /**
     * The open calls of the running generation, guarded by the lock as those of a stopping one are.
     */
    private Set<TrackedCall<?, ?>> open = new HashSet<>();

    @Override
    public <Q, R> ClientCall<Q, R> interceptCall(MethodDescriptor<Q, R> method, CallOptions callOptions, Channel next) {
        return new TrackedCall<>(next.newCall(method, callOptions));
    }

    /**
     * Waits for the calls of the running generation, and cancels those still open at the deadline. The calls started
     * from now on are those of the next generation.
     *
     * @param deadline The deadline, as {@link System#nanoTime()} tells the time
     */
    void endGeneration(long deadline) {
        List<TrackedCall<?, ?>> remaining;
        synchronized (lock) {
            Set<TrackedCall<?, ?>> ending = open;
            open = new HashSet<>();
            try {
                long left = deadline - System.nanoTime();
                while (!ending.isEmpty() && left > 0) {
                    TimeUnit.NANOSECONDS.timedWait(lock, left);
                    left = deadline - System.nanoTime();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            remaining = List.copyOf(ending);
        }
        if (!remaining.isEmpty()) {
            LOG.debug("Cancelling {} gRPC call(s) the stopping generation left open on channels kept across the restart", remaining.size());
        }
        remaining.forEach(TrackedCall::retire);
    }

    /**
     * A call, open from its start until its listener is told that it closed.
     *
     * @param <Q> The request type
     * @param <R> The response type
     */
    private final class TrackedCall<Q, R> extends ForwardingClientCall.SimpleForwardingClientCall<Q, R> {
        /**
         * The calls of the generation that started this one.
         */
        private Set<TrackedCall<?, ?>> generation = Set.of();
        private boolean started;
        private volatile boolean retired;

        TrackedCall(ClientCall<Q, R> delegate) {
            super(delegate);
        }

        @Override
        public void start(Listener<R> responseListener, Metadata headers) {
            synchronized (lock) {
                generation = open;
                generation.add(this);
            }
            try {
                super.start(new TrackedListener<>(responseListener, this), headers);
            } catch (RuntimeException | Error e) {
                ended();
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
                delegate().cancel("The application restarted", null);
            } catch (RuntimeException e) {
                LOG.debug("Cannot cancel a gRPC call of the stopping generation", e);
            }
        }

        private void ended() {
            synchronized (lock) {
                generation.remove(this);
                lock.notifyAll();
            }
        }
    }

    /**
     * The listener of a call, told nothing more once the generation of the call stopped but that the call closed.
     *
     * @param <R> The response type
     */
    private static final class TrackedListener<R> extends ForwardingClientCallListener.SimpleForwardingClientCallListener<R> {
        private final TrackedCall<?, R> call;

        TrackedListener(ClientCall.Listener<R> delegate, TrackedCall<?, R> call) {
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
            } finally {
                call.ended();
            }
        }
    }
}
