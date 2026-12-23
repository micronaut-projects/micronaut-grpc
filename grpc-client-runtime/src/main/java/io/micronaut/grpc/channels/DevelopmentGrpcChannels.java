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

import io.grpc.ClientInterceptor;
import io.grpc.ManagedChannel;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.netty.NettyChannelBuilder;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.WatchableBeanContext;
import io.micronaut.context.watch.ReloadingConfigurationWatcher;
import io.micronaut.context.event.BeanCreatedEventListener;
import io.micronaut.core.type.Argument;
import io.micronaut.grpc.client.circuitbreaker.GrpcCircuitBreakerRegistry;
import io.micronaut.grpc.client.propagation.GrpcClientContextPropagationInterceptor;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.qualifiers.Qualifiers;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.context.annotation.Retain;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.core.annotation.Internal;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The gRPC channels kept across the restarts of the application in development mode, with their connections, so that
 * the next generation's clients call on connections that are already open. A channel is built once, by the factory of
 * the first generation that asks for it, with an executor that runs each callback on the executor of the running
 * generation, so that it holds nothing of a generation: the factory only keeps a channel here when no interceptor is
 * applied to it but the stateless ones that propagate the context, it has no circuit breaker, no executor of its
 * own and no certificates, which may be renewed in place, no listener customizes its builder, and its name resolver is
 * not a bean of the context or a class of the application.
 *
 * <p>Retained across restarts until a change under {@value GrpcDefaultManagedChannelConfiguration#PREFIX} or
 * {@value GrpcManagedChannelConfiguration#PREFIX}, which configure the channels: the next generation then builds its
 * own, and these are shut down with the stopped context. A channel no generation asked for while it ran is shut down
 * as that generation stops. Each generation calls on a kept channel through a {@link DevelopmentGrpcChannel} of its own:
 * a call still open as the generation stops, such as a stream, is cancelled, and the generation can start no other.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
@Singleton
@Retain(invalidatedBy = {GrpcDefaultManagedChannelConfiguration.PREFIX, GrpcManagedChannelConfiguration.PREFIX})
@DevelopmentActive
final class DevelopmentGrpcChannels {

    private static final Logger LOG = LoggerFactory.getLogger(DevelopmentGrpcChannels.class);
    /**
     * The listeners of the channel builder known to leave nothing of a generation on a channel: the one of service
     * discovery customizes nothing, and only makes sure its name resolver is registered, which keeps the channel from
     * being retained in its own right.
     */
    private static final Set<String> SURVIVING_LISTENERS = Set.of("io.micronaut.grpc.discovery.GrpcNameResolverProvider$ManagedChannelBuilderListener");

    /**
     * How long the calls of a stopping generation, or of a channel that is no longer kept, may take to finish before
     * they are cancelled.
     */
    private static final long DRAIN_NANOS = TimeUnit.SECONDS.toNanos(1);
    /**
     * The interceptors applied by default, which hold nothing: what they propagate belongs to each call.
     */
    private static final Set<Class<?>> SURVIVING_INTERCEPTORS = Set.of(
        GrpcClientContextPropagationInterceptor.class,
        GrpcClientContextPropagationInterceptor.Restoring.class
    );

    private final Map<String, ManagedChannel> channels = new LinkedHashMap<>();
    private final Set<String> claimed = new HashSet<>();
    private final Executor executor = new GenerationExecutor();
    private final AtomicInteger holdThreads = new AtomicInteger();
    private final AtomicReference<@Nullable Executor> current = new AtomicReference<>();
    private @Nullable ExecutorService holdExecutor;
    private boolean closed;
    /**
     * Whether the channels terminated as this bean closed, after which its executor is shut down.
     */
    private boolean terminated;

    /**
     * Created once, as the first generation starts, and kept from then on.
     */
    DevelopmentGrpcChannels() {
        initializeChannelReferences();
    }

    /**
     * The channel of the running generation for a key: the one kept, or one built and kept from now on, unless what
     * the channel would be built from belongs to the generation. The context is the generation's, and is not kept. The
     * generation is given a {@link DevelopmentGrpcChannel} of its own on the channel, which stops with it.
     *
     * @param context The context of the running generation
     * @param key The key of the channel
     * @param target The target of the channel, the name of its configuration
     * @return The channel, or null when it cannot be kept: the factory then builds it as outside development mode
     */
    @Nullable ManagedChannel channel(ApplicationContext context, String key, String target) {
        ExecutorService generationExecutor = context.getBean(ExecutorService.class, Qualifiers.byName(TaskExecutors.IO));
        if (current.get() != generationExecutor) {
            // the first channel of the generation
            activate(generationExecutor);
            watchConfiguration(context);
        }
        String refusal = refusal(context, target);
        if (refusal != null) {
            LOG.debug("gRPC channel [{}] is not retained across restarts: {}", target, refusal);
            release(key);
            return null;
        }
        ManagedChannel kept = channel(key);
        if (kept != null) {
            return new DevelopmentGrpcChannel(kept, generationExecutor, this::dispatch);
        }
        return build(key, context.createBean(NettyChannelBuilder.class, target), generationExecutor);
    }

    /**
     * A change of the configuration of the channels restarts the application while channels are kept, so that the
     * restart releases them and the next generation builds them from it. A full refresh, which does not say what
     * changed, does so when the configuration of the channels is no longer the one the generation started with. The
     * watch belongs to the context.
     */
    private void watchConfiguration(ApplicationContext context) {
        if (!(context instanceof WatchableBeanContext watchable)) {
            return;
        }
        Map<String, Map<String, Object>> started = configurationOf(context);
        ReloadingConfigurationWatcher watcher = change -> {
            if (change.initial() || isEmpty() || change.all() && started.equals(configurationOf(context))) {
                return ReloadingConfigurationWatcher.Outcome.IGNORED;
            }
            return ReloadingConfigurationWatcher.Outcome.REQUIRES_RESTART;
        };
        watchable.configuration(GrpcDefaultManagedChannelConfiguration.PREFIX).watchReloading(watcher);
        watchable.configuration(GrpcManagedChannelConfiguration.PREFIX).watchReloading(watcher);
    }

    /**
     * The configuration of the channels, as the environment resolves it now.
     */
    private static Map<String, Map<String, Object>> configurationOf(ApplicationContext context) {
        return Map.of(
            GrpcDefaultManagedChannelConfiguration.PREFIX, new LinkedHashMap<>(context.getEnvironment().getProperties(GrpcDefaultManagedChannelConfiguration.PREFIX)),
            GrpcManagedChannelConfiguration.PREFIX, new LinkedHashMap<>(context.getEnvironment().getProperties(GrpcManagedChannelConfiguration.PREFIX))
        );
    }

    private synchronized boolean isEmpty() {
        return channels.isEmpty();
    }

    /**
     * Why a channel cannot be kept, if it cannot: an interceptor, which is a bean of the generation, would be applied
     * to it; it has a circuit breaker, which is an interceptor made by a bean of the generation, or an executor of its
     * own, in place of the one the callbacks of the kept channels run on; it reads certificates, which may be renewed
     * under the same name and are only read as a channel is built; a listener would customize its builder; or
     * its name resolver is a bean of the generation, such as the one of service discovery, or a class of the
     * application.
     */
    private static @Nullable String refusal(ApplicationContext context, String target) {
        for (ClientInterceptor interceptor : context.getBeansOfType(ClientInterceptor.class)) {
            // the exact classes: a subclass of the application is not known to hold nothing
            if (!SURVIVING_INTERCEPTORS.contains(interceptor.getClass())) {
                return "the client interceptor " + interceptor.getClass().getName() + " applies to it";
            }
        }
        if (context.findBean(GrpcCircuitBreakerRegistry.class).flatMap(registry -> registry.findInterceptor(target)).isPresent()) {
            return "it has a circuit breaker";
        }
        if (GrpcChannelExecutors.resolve(context, target).isPresent()) {
            return "it has an executor of its own";
        }
        if (GrpcChannelSslSupport.isConfigured(target, context.getEnvironment())) {
            return "it reads certificates, which may be renewed";
        }
        for (BeanDefinition<BeanCreatedEventListener> definition : context.getBeanDefinitions(BeanCreatedEventListener.class)) {
            List<Argument<?>> arguments = definition.getTypeArguments(BeanCreatedEventListener.class);
            // a listener, of the application or of a dependency, may leave on the channel what refers to a bean of
            // the generation, such as an interceptor or an executor
            if (!arguments.isEmpty() && arguments.get(0).getType().isAssignableFrom(NettyChannelBuilder.class)
                && !SURVIVING_LISTENERS.contains(definition.getBeanType().getName())) {
                return "a listener customizes the channel builder in " + definition.getBeanType().getName();
            }
        }
        if (!context.getBeansOfType(NameResolverProvider.class).isEmpty()) {
            return "the context registers a name resolver";
        }
        NameResolverProvider resolver = resolverOf(context, target);
        if (resolver != null && isApplicationClass(resolver.getClass())) {
            return "its name resolver " + resolver.getClass().getName() + " is a class of the application";
        }
        return null;
    }

    /**
     * The name resolver of the target the configuration of a channel names, from the registry the channel builder
     * resolves it with; none for a channel to a socket address.
     */
    private static @Nullable NameResolverProvider resolverOf(ApplicationContext context, String target) {
        String prefix = GrpcManagedChannelConfiguration.PREFIX + '.' + target;
        if (context.getEnvironment().containsProperty(prefix + GrpcManagedChannelConfiguration.SETTING_URL)) {
            // a host and port, resolved with the default scheme, or another socket address, resolved directly
            return NameResolverRegistry.getDefaultRegistry().getProviderForScheme(NameResolverRegistry.getDefaultRegistry().getDefaultScheme());
        }
        String uri = context.getEnvironment().getProperty(prefix + GrpcManagedChannelConfiguration.SETTING_TARGET, String.class).orElse(target);
        String scheme = null;
        try {
            scheme = new URI(uri).getScheme();
        } catch (URISyntaxException e) {
            // not a URI: resolved with the default scheme
        }
        NameResolverRegistry registry = NameResolverRegistry.getDefaultRegistry();
        NameResolverProvider provider = scheme == null ? null : registry.getProviderForScheme(scheme);
        return provider != null ? provider : registry.getProviderForScheme(registry.getDefaultScheme());
    }

    /**
     * Whether a class was loaded by neither the classloader of this module nor one of its parents.
     */
    private static boolean isApplicationClass(Class<?> type) {
        ClassLoader loader = type.getClassLoader();
        if (loader == null) {
            return false;
        }
        for (ClassLoader module = DevelopmentGrpcChannels.class.getClassLoader(); module != null; module = module.getParent()) {
            if (module == loader) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runs the callbacks of the channels on the executor of a generation from now on.
     *
     * @param generationExecutor The executor of the generation
     */
    void activate(Executor generationExecutor) {
        current.set(generationExecutor);
    }

    /**
     * The channel kept under a key, claimed by the running generation.
     *
     * @param key The key
     * @return The channel, or null when none is kept under the key
     */
    synchronized @Nullable ManagedChannel channel(String key) {
        ManagedChannel channel = channels.get(key);
        if (channel == null) {
            return null;
        }
        if (channel.isShutdown()) {
            channels.remove(key);
            return null;
        }
        claimed.add(key);
        LOG.debug("gRPC channel [{}] retained across the restart", key);
        return channel;
    }

    /**
     * Builds a channel to keep under a key.
     *
     * @param key The key
     * @param builder The builder of the generation, given the executor of this bean
     * @param generationExecutor The executor of the generation
     * @return The channel
     */
    private ManagedChannel build(String key, NettyChannelBuilder builder, ExecutorService generationExecutor) {
        builder.executor(executor);
        // built on a thread of this bean: gRPC keeps the stack the channel was built from, as its allocation site, for
        // as long as the channel lives, and a stack through the application's classes would keep its generation
        ManagedChannel channel = CompletableFuture.supplyAsync(builder::build, holdExecutor()).join();
        ManagedChannel unused;
        ManagedChannel kept;
        synchronized (this) {
            if (closed) {
                return channel;
            }
            ManagedChannel existing = channels.get(key);
            if (existing != null && !existing.isShutdown()) {
                // built for the same key at the same time, such as for a Channel and a ManagedChannel injected under
                // the same name: every caller gets the channel kept first, and the other is shut down
                kept = existing;
                unused = channel;
            } else {
                channels.put(key, channel);
                kept = channel;
                unused = existing;
            }
            claimed.add(key);
        }
        if (unused != null) {
            unused.shutdown();
        }
        return new DevelopmentGrpcChannel(kept, generationExecutor, this::dispatch);
    }

    /**
     * Shuts the channel kept under a key down: the running generation builds its own.
     *
     * @param key The key
     */
    void release(String key) {
        ManagedChannel released;
        synchronized (this) {
            released = channels.remove(key);
        }
        if (released != null) {
            drain(List.of(released), System.nanoTime() + DRAIN_NANOS);
        }
    }

    /**
     * Shuts channels down, and cancels the calls that do not finish in time: nothing refers to these channels anymore,
     * so that a call left running, such as a stream to another server, would keep its connection open for good.
     * Returns once the channels terminated, which the cancelled calls are given some time for: a channel that is not
     * kept closes its calls on the executor of the generation, which stops next, and never terminates without it.
     */
    private static void drain(List<ManagedChannel> released, long deadline) {
        released.forEach(ManagedChannel::shutdown);
        try {
            if (!awaitTermination(released, deadline)) {
                released.forEach(ManagedChannel::shutdownNow);
                if (!awaitTermination(released, System.nanoTime() + DRAIN_NANOS)) {
                    LOG.debug("gRPC channels did not terminate in time: {}", released);
                }
            }
        } catch (InterruptedException e) {
            released.forEach(ManagedChannel::shutdownNow);
            Thread.currentThread().interrupt();
        }
    }

    private static boolean awaitTermination(List<ManagedChannel> released, long deadline) throws InterruptedException {
        boolean terminated = true;
        for (ManagedChannel channel : released) {
            terminated &= channel.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
        return terminated;
    }

    /**
     * Called once as a generation stops: the callbacks wait for the next generation's executor, and the channels that
     * are not kept for the next generation are shut down, those built for this one alone and those it did not ask for.
     * The calls still open on the kept ones are cancelled once they had the time to finish.
     *
     * @param generationChannels The channels the generation was given here, and those built for it alone
     */
    void generationEnded(Collection<ManagedChannel> generationChannels) {
        current.set(null);
        List<ManagedChannel> released = new ArrayList<>();
        List<DevelopmentGrpcChannel> ending = new ArrayList<>();
        for (ManagedChannel channel : generationChannels) {
            if (channel instanceof DevelopmentGrpcChannel onKept) {
                onKept.end();
                ending.add(onKept);
            } else {
                released.add(channel);
            }
        }
        synchronized (this) {
            for (Iterator<Map.Entry<String, ManagedChannel>> iterator = channels.entrySet().iterator(); iterator.hasNext(); ) {
                Map.Entry<String, ManagedChannel> entry = iterator.next();
                if (!claimed.contains(entry.getKey())) {
                    iterator.remove();
                    released.add(entry.getValue());
                }
            }
            claimed.clear();
        }
        long deadline = System.nanoTime() + DRAIN_NANOS;
        drain(released, deadline);
        DevelopmentGrpcChannel.drain(ending, deadline);
    }

    /**
     * Shuts the channels down: a change released them, or the development runtime closes.
     */
    @PreDestroy
    void close() {
        List<ManagedChannel> released;
        ExecutorService hold;
        synchronized (this) {
            closed = true;
            released = new ArrayList<>(channels.values());
            channels.clear();
        }
        // the callbacks of the shutdown still run on the executor of this bean, which is shut down once the channels
        // terminated
        drain(released, System.nanoTime() + DRAIN_NANOS);
        synchronized (this) {
            terminated = true;
            hold = holdExecutor;
            holdExecutor = null;
        }
        if (hold != null) {
            hold.shutdown();
        }
    }

    /**
     * Runs a task on a thread of this bean, or rejects it once this bean shut them down.
     */
    private void dispatch(Runnable task) {
        Executor hold = holdExecutor();
        if (!(hold instanceof ExecutorService)) {
            throw new RejectedExecutionException("The gRPC channels of the development mode are closed");
        }
        hold.execute(task);
    }

    private synchronized Executor holdExecutor() {
        if (terminated) {
            // a callback a channel still hands over once it terminated, run where it is handed over
            return Runnable::run;
        }
        ExecutorService hold = holdExecutor;
        if (hold == null) {
            hold = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "grpc-dev-channel-" + holdThreads.incrementAndGet());
                thread.setDaemon(true);
                // not the loader of the generation that happens to start the thread: it would keep it reachable
                thread.setContextClassLoader(DevelopmentGrpcChannels.class.getClassLoader());
                return thread;
            });
            holdExecutor = hold;
        }
        return hold;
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
        thread.setContextClassLoader(DevelopmentGrpcChannels.class.getClassLoader());
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs the callbacks of the channels on the executor of the running generation, or on a thread of this bean while
     * none runs, or once that generation's executor no longer accepts them.
     */
    private final class GenerationExecutor implements Executor {
        @Override
        public void execute(Runnable task) {
            Executor running = current.get();
            if (running != null) {
                try {
                    running.execute(task);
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
