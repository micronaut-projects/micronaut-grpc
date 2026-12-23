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
package io.micronaut.grpc.server;

import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.HandlerRegistry;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.NettyChannelBuilder;
import io.micronaut.context.annotation.Retain;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.context.reload.RequestAdmission;
import io.micronaut.core.annotation.Internal;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The gRPC server kept across the restarts of the application in development mode, with its port, its connections
 * and its event loops. It is built once, from the server builder of the first generation that uses it, with two
 * indirections in place of what the application provides, so that it holds nothing of a generation:
 *
 * <ul>
 *     <li>its handler registry is a fallback registry that looks the methods up in the registry of the running
 *     generation, made of that generation's services, with that generation's interceptors applied to each;</li>
 *     <li>its executor runs each task on the executor of the running generation.</li>
 * </ul>
 *
 * <p>While the development launcher compiles and applies a batch of changes, a call that arrives is held, as the
 * launcher's {@link RequestAdmission} holds HTTP requests, for at most its hold timeout, after which it is answered
 * with {@code UNAVAILABLE}. While one generation stops and the next starts, a call that arrives waits for the next
 * generation, for as long as the stopping generation may wait for its calls, the server's await termination, and 30
 * seconds more, rather than failing: the method is looked up, on a thread of this bean, once the next generation is
 * running. A call of the stopping generation, or of services it replaced in place, that is still running once the
 * await termination elapsed, such as a stream left open, is closed with {@code UNAVAILABLE}, so that nothing of that
 * generation stays reachable.</p>
 *
 * <p>Retained across restarts until a change under {@value GrpcServerConfiguration#PREFIX}, which configures the
 * server: the next generation then builds its own server, and this one is shut down with the stopped context. It
 * copies the await termination of the configuration and keeps no configuration bean. A generation that does not use
 * it, because the server is disabled or would hold what the application provides, shuts its server down first.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
@Singleton
@Retain(invalidatedBy = GrpcServerConfiguration.PREFIX)
@DevelopmentActive
final class DevelopmentGrpcServer {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentGrpcServer.class);
    /**
     * How long a call waits for the next generation to start, beyond the time the stopping one waits for its calls.
     */
    private static final Duration NEXT_GENERATION_START = Duration.ofSeconds(30);
    private static final MethodDescriptor.Marshaller<InputStream> RAW = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(InputStream value) {
            return value;
        }

        @Override
        public InputStream parse(InputStream stream) {
            return stream;
        }
    };

    private final Object lock = new Object();
    private final GenerationRegistry registry = new GenerationRegistry();
    private final GenerationExecutor executor = new GenerationExecutor();
    private final AtomicInteger holdThreads = new AtomicInteger();
    private @Nullable Server server;
    private boolean started;
    private final AtomicReference<@Nullable Generation> current = new AtomicReference<>();
    /**
     * The generations replaced in place while calls of theirs were running, drained with the one that stops.
     */
    private final List<Generation> replacedGenerations = new ArrayList<>();
    /**
     * Whether a generation used the server since the last one ended.
     */
    private boolean claimed;
    private boolean closed;
    /**
     * Whether the server terminated as this bean closed, after which its executor is shut down.
     */
    private boolean terminated;
    /**
     * How long a call waits for the next generation, and a stopping generation for its calls.
     */
    private volatile Duration timeout = GrpcServerConfiguration.DEFAULT_AWAIT_TERMINATION;
    /**
     * Runs the tasks of the server while no generation runs, made on first use.
     */
    private @Nullable ExecutorService holdExecutor;
    /**
     * The admission of the development launcher, which holds the calls that arrive while it compiles and applies a
     * batch of changes; null when no launcher runs the process.
     */
    private final @Nullable RequestAdmission admission;

    /**
     * Created once, as the first generation starts, and kept from then on.
     */
    @Inject
    DevelopmentGrpcServer() {
        this(RequestAdmission.current());
    }

    /**
     * @param admission The admission of the development launcher, if one runs the process
     */
    DevelopmentGrpcServer(@Nullable RequestAdmission admission) {
        this.admission = admission;
        initializeChannelReferences();
    }

    /**
     * Sets the indirections on the builder of a generation, in place of the services, interceptors and executor of
     * the generation, which the generation activates as it starts.
     *
     * @param builder The builder
     * @param awaitTermination How long a stopping generation waits for its calls
     */
    void prepare(ServerBuilder<?> builder, Duration awaitTermination) {
        timeout = awaitTermination;
        builder.fallbackHandlerRegistry(registry);
        builder.executor(executor);
    }

    /**
     * The server: the one kept, or one built from the builder, which {@link #prepare} prepared, for the next ones.
     *
     * @param builder The builder of the generation
     * @return The server
     */
    Server server(ServerBuilder<?> builder) {
        synchronized (lock) {
            claimed = true;
            Server kept = server;
            if (kept != null && !kept.isShutdown()) {
                LOG.debug("gRPC server on {} retained across the restart", kept.getListenSockets());
                return kept;
            }
            Server built = builder.build();
            server = built;
            started = false;
            return built;
        }
    }

    /**
     * Starts the server unless it runs already.
     *
     * @throws IOException When it cannot bind
     */
    void start() throws IOException {
        synchronized (lock) {
            Server kept = server;
            if (kept != null && !started) {
                kept.start();
                started = true;
            }
        }
    }

    /**
     * Whether the given server is this one's.
     *
     * @param candidate The server
     * @return True if kept here
     */
    boolean holds(Server candidate) {
        synchronized (lock) {
            return server == candidate;
        }
    }

    /**
     * Makes the services of a generation the ones the server serves, at once: a call looks its method up in the
     * registry of one generation or the next, never in none.
     *
     * @param generation The generation
     */
    void activate(Generation generation) {
        synchronized (lock) {
            Generation replaced = current.get();
            if (replaced != null && replaced != generation) {
                // replaced in place: its calls in flight finish on it, and are drained with the generation that stops
                replacedGenerations.add(replaced);
            }
            // one that has no call left is retired at once, so that a call that looked its method up on it before it
            // was replaced is refused rather than left running once it is no longer tracked here
            replacedGenerations.removeIf(Generation::retireIfIdle);
            current.set(generation);
            lock.notifyAll();
        }
    }

    /**
     * The generation stops: calls that arrive from now on wait for the next one, and those in flight on it may finish
     * within the await termination, after which they are closed.
     *
     * @param generation The generation
     */
    void deactivate(Generation generation) {
        List<Generation> stopping = new ArrayList<>();
        synchronized (lock) {
            if (current.get() == generation) {
                current.set(null);
            }
            stopping.addAll(replacedGenerations);
            replacedGenerations.clear();
        }
        stopping.add(generation);
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline && !stopping.stream().allMatch(Generation::isIdle)) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Generation stopped : stopping) {
            stopped.retireCalls(timeout);
        }
    }

    /**
     * Shuts the server down: the generation running does not use it, and builds its own.
     */
    void release() {
        Server released;
        synchronized (lock) {
            released = server;
            server = null;
            started = false;
            current.set(null);
            lock.notifyAll();
        }
        shutdown(released);
    }

    /**
     * Called as a generation stops: a server no generation used while it ran is shut down, the application no longer
     * serving it.
     */
    void generationEnded() {
        boolean unclaimed;
        synchronized (lock) {
            unclaimed = !claimed && server != null;
            claimed = false;
        }
        if (unclaimed) {
            LOG.debug("No generation used the retained gRPC server: it is shut down");
            release();
        }
    }

    /**
     * Shuts the server down: a change released it, or the development runtime closes.
     */
    @PreDestroy
    void close() {
        synchronized (lock) {
            closed = true;
        }
        // the callbacks of the shutdown still run on the executor of this bean, which is shut down once the server
        // terminated
        release();
        ExecutorService hold;
        synchronized (lock) {
            terminated = true;
            hold = holdExecutor;
            holdExecutor = null;
        }
        if (hold != null) {
            hold.shutdown();
        }
    }

    private void shutdown(@Nullable Server released) {
        if (released == null) {
            return;
        }
        released.shutdown();
        try {
            if (!released.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                released.shutdownNow();
            }
        } catch (InterruptedException e) {
            released.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private @Nullable Generation awaitGeneration() {
        Generation running = current.get();
        if (running != null) {
            return running;
        }
        // the stopping generation may wait for its calls for the whole await termination before the next one starts
        long deadline = System.nanoTime() + timeout.toNanos() + NEXT_GENERATION_START.toNanos();
        synchronized (lock) {
            while (current.get() == null && !closed && server != null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(lock, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return current.get();
        }
    }

    /**
     * Waits while the development launcher compiles and applies a batch of changes, so that a call is not answered by
     * a generation about to be replaced, for at most the launcher's hold timeout. A restart grants admission as it
     * drains the running generation: the call then waits for the next one in {@link #awaitGeneration()}.
     *
     * @return False when the hold timed out, or the wait was interrupted: the running generation, about to be replaced,
     * must not answer the call then
     */
    private boolean awaitAdmission() {
        RequestAdmission launcher = admission;
        if (launcher == null || launcher.isAdmitted()) {
            return true;
        }
        try {
            return launcher.awaitAdmission(launcher.holdTimeout());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private Executor holdExecutor() {
        synchronized (lock) {
            if (terminated) {
                // a task the server still hands over once it terminated, run where it is handed over
                return Runnable::run;
            }
            ExecutorService hold = holdExecutor;
            if (hold == null) {
                hold = Executors.newCachedThreadPool(runnable -> {
                    Thread thread = new Thread(runnable, "grpc-dev-hold-" + holdThreads.incrementAndGet());
                    thread.setDaemon(true);
                    // not the loader of the generation that happens to start the thread: it would keep it reachable
                    thread.setContextClassLoader(DevelopmentGrpcServer.class.getClassLoader());
                    return thread;
                });
                holdExecutor = hold;
            }
            return hold;
        }
    }

    /**
     * Builds a channel, and shuts it down at once, on a thread of its own, before any generation builds one. As the
     * first channel of the process is built, gRPC initializes the class it tracks the channels that are not shut
     * down with ({@code io.grpc.internal.ManagedChannelOrphanWrapper.ManagedChannelReference}), which creates an
     * exception, and so keeps the stack of the thread that built that channel, for the life of the process: a stack
     * through the classes of a generation would keep that generation reachable. Only public API is used, so that this
     * holds whatever that class is named; the channel never connects. Should it fail, the generation that builds the
     * first channel may stay reachable after it stops, which affects development mode only.
     */
    private static void initializeChannelReferences() {
        Thread thread = new Thread(() -> {
            try {
                NettyChannelBuilder.forAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                    .usePlaintext()
                    .build()
                    .shutdownNow();
            } catch (RuntimeException | LinkageError e) {
                LOG.debug("Cannot build the first gRPC channel on a thread of its own", e);
            }
        }, "grpc-dev-init");
        thread.setDaemon(true);
        thread.setContextClassLoader(DevelopmentGrpcServer.class.getClassLoader());
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * What a generation serves: its services, with its interceptors applied, and the executor its calls run on. Each
     * of its calls is tracked, so that it can be waited for, or closed, as the generation stops.
     */
    static final class Generation implements ServerInterceptor {
        private final Map<String, ServerServiceDefinition> served = new LinkedHashMap<>();
        private final Map<String, ServerMethodDefinition<?, ?>> methods = new LinkedHashMap<>();
        private final Executor executor;
        private final Set<TrackedCall<?, ?>> calls = ConcurrentHashMap.newKeySet();
        /**
         * Guards the registration of a call against the retirement of the generation.
         */
        private final Object callLock = new Object();
        /**
         * Whether the calls of the generation were retired, guarded by {@link #callLock}.
         */
        private boolean retired;
        /**
         * The calls whose method was looked up on the generation, and that are not tracked yet, guarded by
         * {@link #callLock}: a stopping generation waits for them as it does for those it tracks.
         */
        private int reserved;

        /**
         * @param services The services
         * @param interceptors The interceptors, in the order the server builder would have been given them
         * @param executor The executor
         */
        Generation(List<ServerServiceDefinition> services, List<ServerInterceptor> interceptors, Executor executor) {
            this.executor = executor;
            for (ServerServiceDefinition service : services) {
                // what the server applies to every call, applied to each service: the last interceptor runs first,
                // and the tracking before them all
                // a later service of the same name replaces an earlier one, as in the server builder
                served.put(service.getServiceDescriptor().getName(), ServerInterceptors.intercept(ServerInterceptors.intercept(service, interceptors), this));
            }
            for (ServerServiceDefinition service : served.values()) {
                for (ServerMethodDefinition<?, ?> method : service.getMethods()) {
                    methods.put(method.getMethodDescriptor().getFullMethodName(), method);
                }
            }
        }

        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            TrackedCall<Q, R> tracked = new TrackedCall<>(call);
            synchronized (callLock) {
                if (reserved > 0) {
                    reserved--;
                }
                if (retired) {
                    // looked up on this generation before it stopped, and not started before its calls were drained
                    // and retired: its services may be destroyed, so the call is not started on them
                    call.close(Status.UNAVAILABLE.withDescription("The application restarted"), new Metadata());
                    return new ServerCall.Listener<>() { };
                }
                calls.add(tracked);
            }
            ServerCall.Listener<Q> listener;
            try {
                listener = next.startCall(tracked, headers);
            } catch (RuntimeException | Error e) {
                calls.remove(tracked);
                throw e;
            }
            // the call stays tracked until the application has handled its end, so that a stopping generation waits
            // for that code too
            return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(listener) {
                @Override
                public void onComplete() {
                    try {
                        super.onComplete();
                    } finally {
                        calls.remove(tracked);
                    }
                }

                @Override
                public void onCancel() {
                    try {
                        super.onCancel();
                    } finally {
                        calls.remove(tracked);
                    }
                }
            };
        }

        /**
         * Reserves a call whose method was looked up on the generation, until it is tracked.
         *
         * @return False when the generation was retired: the call is served by the next one
         */
        boolean reserve() {
            synchronized (callLock) {
                if (retired) {
                    return false;
                }
                reserved++;
                return true;
            }
        }

        /**
         * Whether no call of the generation is running, or about to.
         */
        boolean isIdle() {
            synchronized (callLock) {
                return calls.isEmpty() && reserved == 0;
            }
        }

        /**
         * Retires the generation if no call of it is running, or about to.
         *
         * @return Whether it was retired
         */
        boolean retireIfIdle() {
            synchronized (callLock) {
                if (calls.isEmpty() && reserved == 0) {
                    retired = true;
                }
                return retired;
            }
        }

        /**
         * Closes the calls still running once the generation was waited for. A call admitted from now on is refused.
         */
        void retireCalls(Duration timeout) {
            List<TrackedCall<?, ?>> remaining;
            synchronized (callLock) {
                retired = true;
                reserved = 0;
                remaining = new ArrayList<>(calls);
                calls.clear();
            }
            if (!remaining.isEmpty()) {
                LOG.debug("Closing {} gRPC call(s) of the stopping generation still running after {} ms", remaining.size(), timeout.toMillis());
            }
            for (TrackedCall<?, ?> call : remaining) {
                call.retire();
            }
        }
    }

    /**
     * A call of a generation: its methods are serialized, so that the generation can close it from the thread that
     * stops it, after which what the application does with it is ignored.
     *
     * @param <Q> The request type
     * @param <R> The response type
     */
    private static final class TrackedCall<Q, R> extends ForwardingServerCall.SimpleForwardingServerCall<Q, R> {
        private boolean closed;

        TrackedCall(ServerCall<Q, R> delegate) {
            super(delegate);
        }

        @Override
        public synchronized void request(int numMessages) {
            if (!closed) {
                super.request(numMessages);
            }
        }

        @Override
        public synchronized void sendHeaders(Metadata headers) {
            if (!closed) {
                super.sendHeaders(headers);
            }
        }

        @Override
        public synchronized void sendMessage(R message) {
            if (!closed) {
                super.sendMessage(message);
            }
        }

        @Override
        public synchronized void close(Status status, Metadata trailers) {
            if (!closed) {
                // still tracked: gRPC delivers onComplete or onCancel after the close, and the call ends with it
                closed = true;
                super.close(status, trailers);
            }
        }

        @Override
        public synchronized void setMessageCompression(boolean enabled) {
            if (!closed) {
                super.setMessageCompression(enabled);
            }
        }

        @Override
        public synchronized void setCompression(String compressor) {
            if (!closed) {
                super.setCompression(compressor);
            }
        }

        synchronized void retire() {
            if (!closed) {
                closed = true;
                try {
                    super.close(Status.UNAVAILABLE.withDescription("The application restarted"), new Metadata());
                } catch (RuntimeException e) {
                    LOG.debug("Cannot close a gRPC call of the stopping generation", e);
                }
            }
        }
    }

    /**
     * Looks the methods up in the registry of the running generation, waiting for the next one while none runs.
     */
    private final class GenerationRegistry extends HandlerRegistry {
        @Override
        public List<ServerServiceDefinition> getServices() {
            Generation running = current.get();
            return running == null ? List.of() : List.copyOf(running.served.values());
        }

        @Override
        public @Nullable ServerMethodDefinition<?, ?> lookupMethod(String methodName, @Nullable String authority) {
            if (!awaitAdmission()) {
                return unavailable(methodName, "The application is reloading and did not finish in time; retry shortly");
            }
            while (true) {
                Generation running = awaitGeneration();
                if (running == null) {
                    return unavailable(methodName, "The application is not running");
                }
                ServerMethodDefinition<?, ?> method = running.methods.get(methodName);
                if (method == null || running.reserve()) {
                    // reserved, the call is waited for as the generation stops, until it starts on it
                    return method;
                }
                // retired as the method was looked up: no longer the running generation, the next one serves the call
            }
        }

        private ServerMethodDefinition<InputStream, InputStream> unavailable(String methodName, String description) {
            MethodDescriptor<InputStream, InputStream> method = MethodDescriptor.newBuilder(RAW, RAW)
                .setFullMethodName(methodName)
                .setType(MethodDescriptor.MethodType.UNKNOWN)
                .build();
            return ServerMethodDefinition.create(method, (call, headers) -> {
                call.close(Status.UNAVAILABLE.withDescription(description), new Metadata());
                return new ServerCall.Listener<>() { };
            });
        }
    }

    /**
     * Runs the tasks of the server on the executor of the running generation, or on a thread of this bean while none
     * runs, or once that generation's executor no longer accepts them.
     */
    private final class GenerationExecutor implements Executor {
        @Override
        public void execute(Runnable task) {
            Generation running = current.get();
            if (running != null) {
                try {
                    running.executor.execute(task);
                    return;
                } catch (RejectedExecutionException e) {
                    // the executor of a stopping generation
                }
            }
            try {
                holdExecutor().execute(task);
            } catch (RejectedExecutionException e) {
                // handed over as this bean shut its executor down
                task.run();
            }
        }
    }
}
