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
package io.micronaut.grpc.dev;

import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.DefaultBeanContext;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.reload.ClassChange;
import io.micronaut.context.reload.ClassChangeEvent;
import io.micronaut.context.reload.ReloadStrategy;
import io.micronaut.context.watch.ReloadingConfigurationWatcher;
import io.micronaut.core.io.socket.SocketUtils;
import io.micronaut.dev.tck.ReloadHarness;
import io.micronaut.dev.tck.ReloadTck;
import io.micronaut.grpc.server.GrpcEmbeddedServer;
import io.micronaut.runtime.context.scope.refresh.ConfigurationRefresher;
import io.micronaut.runtime.context.scope.refresh.RefreshResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs an application with a gRPC service, a server interceptor and a client of a {@code @GrpcChannel} through the
 * development runtime and restarts it. Development mode keeps the gRPC server, with its port, its connections and its
 * event loops, and the channel across the restart; the next generation's services and interceptors answer on them, and
 * nothing of the stopped generation stays reachable. A change under {@code grpc} releases what was kept, and an
 * interceptor of the application keeps the channel from being kept.
 */
class GrpcReloadTest {

    static final String SERVICE = """
        package example;

        import io.grpc.BindableService;
        import io.grpc.ServerServiceDefinition;
        import io.grpc.stub.ServerCalls;
        import io.grpc.stub.StreamObserver;
        import io.micronaut.grpc.dev.Echo;
        import jakarta.inject.Singleton;

        import java.util.List;
        import java.util.concurrent.CopyOnWriteArrayList;

        @Singleton
        public class EchoService implements BindableService {
            private final List<StreamObserver<String>> streams = new CopyOnWriteArrayList<>();

            @Override
            public ServerServiceDefinition bindService() {
                return ServerServiceDefinition.builder(Echo.SERVICE)
                    .addMethod(Echo.UNARY, ServerCalls.asyncUnaryCall((String request, StreamObserver<String> response) -> {
                        response.onNext("%s " + request);
                        response.onCompleted();
                    }))
                    .addMethod(Echo.STREAM, ServerCalls.asyncServerStreamingCall((String request, StreamObserver<String> response) -> {
                        // left open: the stream lasts until the client or the server ends it
                        response.onNext("%1$s " + request);
                        streams.add(response);
                    }))
                    .build();
            }

            public int streams() {
                return streams.size();
            }
        }
        """;

    private static final String SERVER_INTERCEPTOR = """
        package example;

        import io.grpc.Metadata;
        import io.grpc.ServerCall;
        import io.grpc.ServerCallHandler;
        import io.grpc.ServerInterceptor;
        import jakarta.inject.Singleton;

        import java.util.List;
        import java.util.concurrent.CopyOnWriteArrayList;

        @Singleton
        public class CountingInterceptor implements ServerInterceptor {
            private final List<String> received = new CopyOnWriteArrayList<>();

            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                received.add("%s " + call.getMethodDescriptor().getBareMethodName());
                return next.startCall(call, headers);
            }

            public List<String> received() {
                return received;
            }
        }
        """;

    private static final String CLIENT = """
        package example;

        import io.grpc.CallOptions;
        import io.grpc.ManagedChannel;
        import io.grpc.stub.ClientCalls;
        import io.micronaut.grpc.annotation.GrpcChannel;
        import io.micronaut.grpc.dev.Echo;
        import jakarta.inject.Singleton;

        import java.util.concurrent.TimeUnit;

        @Singleton
        public class EchoClient {
            private final ManagedChannel channel;

            public EchoClient(@GrpcChannel("echo") ManagedChannel channel) {
                this.channel = channel;
            }

            public ManagedChannel channel() {
                return channel;
            }

            public String call(String request) {
                return "%s:" + ClientCalls.blockingUnaryCall(channel, Echo.UNARY, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS), request);
            }
        }
        """;

    /**
     * Opens a stream on the channel of the client, leaves it open, and opens another one when it closes.
     */
    private static final String STREAM_CLIENT = """
        package example;

        import io.grpc.CallOptions;
        import io.grpc.Status;
        import io.grpc.stub.ClientCalls;
        import io.grpc.stub.StreamObserver;
        import io.micronaut.grpc.dev.Echo;
        import jakarta.inject.Singleton;

        import java.util.Arrays;
        import java.util.Map;
        import java.util.concurrent.ConcurrentHashMap;

        @Singleton
        public class StreamClient {
            private final Map<String, Object> events = new ConcurrentHashMap<>();
            private final EchoClient client;

            public StreamClient(EchoClient client) {
                this.client = client;
                open("closed", CallOptions.DEFAULT);
            }

            private void open(String closed, CallOptions options) {
                ClientCalls.asyncServerStreamingCall(client.channel().newCall(Echo.STREAM, options), "hello", new StreamObserver<String>() {
                    @Override
                    public void onNext(String message) {
                        events.put(message, true);
                    }

                    @Override
                    public void onError(Throwable error) {
                        long nested = Arrays.stream(new Throwable().getStackTrace()).filter(frame -> frame.getMethodName().equals("onError")).count();
                        if (nested > 1) {
                            events.put("nested", nested);
                        }
                        events.put(closed, Status.fromThrowable(error).getCode().name());
                        if (closed.equals("closed")) {
                            open("reopened", CallOptions.DEFAULT);
                            // on an executor that runs the listener where it is told
                            open("reopened directly", CallOptions.DEFAULT.withExecutor(Runnable::run));
                        }
                    }

                    @Override
                    public void onCompleted() {
                        events.put(closed, "completed");
                    }
                });
            }

            public Map<String, Object> events() {
                return events;
            }
        }
        """;

    private static final String CLIENT_INTERCEPTOR = """
        package example;

        import io.grpc.CallOptions;
        import io.grpc.Channel;
        import io.grpc.ClientCall;
        import io.grpc.ClientInterceptor;
        import io.grpc.MethodDescriptor;
        import jakarta.inject.Singleton;

        @Singleton
        public class TaggingInterceptor implements ClientInterceptor {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return next.newCall(method, callOptions);
            }
        }
        """;

    private static final String TRANSPORT_FILTER = """
        package example;

        import io.grpc.ServerTransportFilter;
        import jakarta.inject.Singleton;

        @Singleton
        public class CountingTransportFilter extends ServerTransportFilter {
        }
        """;

    private static final String BUILDER_LISTENER = """
        package example;

        import io.grpc.netty.NettyServerBuilder;
        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import jakarta.inject.Singleton;

        @Singleton
        public class BuilderListener implements BeanCreatedEventListener<NettyServerBuilder> {
            @Override
            public NettyServerBuilder onCreated(BeanCreatedEvent<NettyServerBuilder> event) {
                return event.getBean();
            }
        }
        """;

    private static final String CHANNEL_BUILDER_LISTENER = """
        package example;

        import io.grpc.netty.NettyChannelBuilder;
        import io.micronaut.context.event.BeanCreatedEvent;
        import io.micronaut.context.event.BeanCreatedEventListener;
        import jakarta.inject.Singleton;

        @Singleton
        public class ChannelBuilderListener implements BeanCreatedEventListener<NettyChannelBuilder> {
            @Override
            public NettyChannelBuilder onCreated(BeanCreatedEvent<NettyChannelBuilder> event) {
                return event.getBean();
            }
        }
        """;

    private static final String SERVER_HOLDER = "io.micronaut.grpc.server.DevelopmentGrpcServer";
    private static final String GENERATION_CHANNEL = "io.micronaut.grpc.channels.DevelopmentGrpcChannel";
    private static final String CHANNELS_HOLDER = "io.micronaut.grpc.channels.DevelopmentGrpcChannels";

    @TempDir
    Path project;

    private ManagedChannel channel;
    private int port;

    @BeforeEach
    void choosePort() {
        port = SocketUtils.findAvailableTcpPort();
    }

    @AfterEach
    void closeChannel() {
        if (channel != null) {
            channel.shutdownNow();
        }
    }

    @Test
    void aRestartKeepsTheServerAndTheChannelAndTheChangedServiceAnswersOnThem() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.CountingInterceptor", SERVER_INTERCEPTOR.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertReloaderPresent(harness.context());

            assertEquals("first hello", call("hello"));
            assertEquals("first:first app", callThroughApplication(harness.context(), "app"));

            ApplicationContext first = harness.context();
            Server server = first.getBean(GrpcEmbeddedServer.class).getServer();
            Object serverHolder = first.getBean(type(first, SERVER_HOLDER));
            Object channelsHolder = first.getBean(type(first, CHANNELS_HOLDER));
            ManagedChannel applicationChannel = applicationChannel(first);
            List<String> firstReceived = received(first, "example.CountingInterceptor");
            assertEquals(List.of("first Unary", "first Unary"), firstReceived);
            first = null;

            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.source("example.CountingInterceptor", SERVER_INTERCEPTOR.formatted("second"));
            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            ApplicationContext second = harness.context();
            assertReloaderPresent(second);

            // the server, its port and its connections are those of the first generation
            ReloadTck.assertRetained(harness, serverHolder);
            ReloadTck.assertRetained(harness, channelsHolder);
            assertSame(server, second.getBean(GrpcEmbeddedServer.class).getServer());
            assertEquals(port, second.getBean(GrpcEmbeddedServer.class).getPort());
            assertFalse(server.isShutdown());

            // the changed service answers, through the interceptor of the new generation, on the same server
            assertEquals("second hello", call("hello"));
            // the channel is the same, and the client of the new generation calls through it
            assertSame(applicationChannel, applicationChannel(second));
            assertEquals("second:second app", callThroughApplication(second, "app"));
            assertFalse(applicationChannel.isShutdown());
            assertEquals(List.of("second Unary", "second Unary"), received(second, "example.CountingInterceptor"));
            assertEquals(List.of("first Unary", "first Unary"), firstReceived, "the retired interceptor intercepted nothing more");
            second = null;
            server = null;
            applicationChannel = null;
            serverHolder = null;
            channelsHolder = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aChangeUnderGrpcReleasesTheServerAndTheChannel() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertEquals("first:first app", callThroughApplication(harness.context(), "app"));
            Server[] firstServer = {harness.context().getBean(GrpcEmbeddedServer.class).getServer()};
            ManagedChannel[] firstChannel = {applicationChannel(harness.context())};

            // the configuration changes, together with a class, so the application restarts
            harness.resource("application.properties", propertiesText(port, Map.of(
                "grpc.server.max-inbound-message-size", "1048576",
                "grpc.channels.echo.max-inbound-message-size", "1048576")));
            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            Server secondServer = harness.context().getBean(GrpcEmbeddedServer.class).getServer();
            assertNotSame(firstServer[0], secondServer);
            assertTrue(firstServer[0].isShutdown(), "the released server is shut down");
            assertNotSame(firstChannel[0], applicationChannel(harness.context()));
            assertTrue(firstChannel[0].isShutdown(), "the released channel is shut down");
            assertEquals(port, harness.context().getBean(GrpcEmbeddedServer.class).getPort());
            assertEquals("second hello", call("hello"));
            assertEquals("second:second app", callThroughApplication(harness.context(), "app"));
            firstServer[0] = null;
            firstChannel[0] = null;
            secondServer = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void anInterceptorOfTheApplicationKeepsTheChannelFromBeingRetained() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.source("example.TaggingInterceptor", CLIENT_INTERCEPTOR);
            harness.start();
            assertEquals("first:first app", callThroughApplication(harness.context(), "app"));
            Server server = harness.context().getBean(GrpcEmbeddedServer.class).getServer();
            ManagedChannel[] firstChannel = {applicationChannel(harness.context())};

            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            // the channel ran the interceptor of the stopped generation: it is not kept, the server is
            assertNotSame(firstChannel[0], applicationChannel(harness.context()));
            assertTrue(firstChannel[0].isShutdown(), "the channel that was not kept is shut down");
            assertSame(server, harness.context().getBean(GrpcEmbeddedServer.class).getServer());
            assertEquals("second:second app", callThroughApplication(harness.context(), "app"));
            firstChannel[0] = null;
            server = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aTransportFilterOfTheApplicationKeepsTheServerFromBeingRetained() throws Exception {
        assertServerNotRetained(Map.of(), "example.CountingTransportFilter", TRANSPORT_FILTER);
    }

    @Test
    void aListenerOfTheServerBuilderInTheApplicationKeepsTheServerFromBeingRetained() throws Exception {
        assertServerNotRetained(Map.of(), "example.BuilderListener", BUILDER_LISTENER);
    }

    @Test
    void aListenerOfTheServerBuilderInADependencyKeepsTheServerFromBeingRetained() throws Exception {
        // a class the development runtime keeps across restarts may still leave a bean of the generation on the server
        assertServerNotRetained(Map.of(DependencyServerBuilderListener.ENABLED, "true"), null, null);
    }

    private void assertServerNotRetained(Map<String, String> extra, String className, String source) throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, extra);
            harness.source("example.EchoService", SERVICE.formatted("first"));
            if (className != null) {
                harness.source(className, source);
            }
            harness.start();
            assertEquals("first hello", call("hello"));
            Server[] firstServer = {harness.context().getBean(GrpcEmbeddedServer.class).getServer()};

            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            // each generation builds and binds its own server, as outside development mode
            assertNotSame(firstServer[0], harness.context().getBean(GrpcEmbeddedServer.class).getServer());
            assertTrue(firstServer[0].isShutdown(), "the server of the stopped generation is shut down");
            assertEquals(port, harness.context().getBean(GrpcEmbeddedServer.class).getPort());
            closeChannel();
            channel = null;
            assertEquals("second hello", call("hello"));
            firstServer[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void anInPlaceChangeThatRetiresAClassloaderRecreatesEveryServiceAndInterceptor() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.CountingInterceptor", SERVER_INTERCEPTOR.formatted("first"));
            harness.start();
            assertEquals("first hello", call("hello"));
            Object service = bean(harness.context(), "example.EchoService");
            Object interceptor = bean(harness.context(), "example.CountingInterceptor");
            Server server = harness.context().getBean(GrpcEmbeddedServer.class).getServer();
            // the kept server lists the services of the running generation
            assertTrue(server.getServices().stream().anyMatch(definition -> definition.getServiceDescriptor().getName().equals(Echo.SERVICE)),
                server.getServices().toString());

            // a class of another generation, which nothing serves, changes in place: nothing is recreated
            changedInPlace(harness, GrpcReloadTest.class.getName());
            assertSame(service, bean(harness.context(), "example.EchoService"));

            ApplicationContext context = harness.context();
            try (URLClassLoader retired = new URLClassLoader(new URL[0], null)) {
                context.publishEvent(new ClassChangeEvent(GrpcReloadTest.class, Set.of(retired), context.getClassLoader(),
                    List.of(), ReloadStrategy.RELOAD));
            }
            context = null;

            assertEquals(1, harness.generation(), "the application did not restart");
            assertNotSame(service, bean(harness.context(), "example.EchoService"), "the service bean is recreated");
            assertNotSame(interceptor, bean(harness.context(), "example.CountingInterceptor"), "the interceptor bean is recreated");
            assertSame(server, harness.context().getBean(GrpcEmbeddedServer.class).getServer());
            assertEquals("first hello", call("hello"));
            assertEquals(List.of("first Unary"), received(harness.context(), "example.CountingInterceptor"));
            service = null;
            interceptor = null;
            server = null;
        }
    }

    @Test
    void aListenerOfTheChannelBuilderInTheApplicationKeepsTheChannelFromBeingRetained() throws Exception {
        assertChannelNotRetained(Map.of(), "example.ChannelBuilderListener", CHANNEL_BUILDER_LISTENER);
    }

    @Test
    void aListenerOfTheChannelBuilderInADependencyKeepsTheChannelFromBeingRetained() throws Exception {
        // a class the development runtime keeps across restarts may still leave a bean of the generation on the channel
        assertChannelNotRetained(Map.of(DependencyChannelBuilderListener.ENABLED, "true"), null, null);
    }

    @Test
    void aChannelWithAnExecutorOfItsOwnIsNotRetained() throws Exception {
        assertChannelNotRetained(Map.of("grpc.channels.echo.executor", "scheduled"), null, null);
    }

    @Test
    void aChannelWithACircuitBreakerIsNotRetained() throws Exception {
        assertChannelNotRetained(Map.of("grpc.channels.echo.circuit-breaker.enabled", "true"), null, null);
    }

    private void assertChannelNotRetained(Map<String, String> extra, String className, String source) throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, extra);
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            if (className != null) {
                harness.source(className, source);
            }
            harness.start();
            assertEquals("first:first app", callThroughApplication(harness.context(), "app"));
            ManagedChannel[] firstChannel = {applicationChannel(harness.context())};

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());

            // the channel may have been given a bean of the stopped generation as it was built
            assertNotSame(firstChannel[0], applicationChannel(harness.context()));
            assertTrue(firstChannel[0].isShutdown(), "the channel that was not kept is shut down");
            assertEquals("second:first app", callThroughApplication(harness.context(), "app"));
            firstChannel[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aChannelToAnAddressIsKeptAndOneTheNextGenerationNoLongerUsesIsShutDown() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // configured with an address and no target, so that the calls only succeed through the address
            properties(harness, port, Map.of("grpc.channels.echo.address", "localhost:" + port));
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            ManagedChannel[] kept = {applicationChannel(harness.context())};
            // an asynchronous call runs its callbacks on the executor of the running generation
            assertEquals("first app", ClientCalls.futureUnaryCall(kept[0].newCall(Echo.UNARY, CallOptions.DEFAULT), "app").get(30, TimeUnit.SECONDS));

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            assertSame(kept[0], applicationChannel(harness.context()));
            assertEquals("first app", ClientCalls.futureUnaryCall(kept[0].newCall(Echo.UNARY, CallOptions.DEFAULT), "app").get(30, TimeUnit.SECONDS));

            // the client of the next generation injects the channel at another injection point: it gets a channel of
            // its own, and the one no generation claimed is shut down as that generation ends
            harness.source("example.EchoClient", CLIENT.formatted("third")
                .replace("ManagedChannel channel)", "ManagedChannel other)")
                .replace("this.channel = channel;", "this.channel = other;"));
            harness.reload();
            assertEquals(3, harness.generation());
            assertNotSame(kept[0], applicationChannel(harness.context()));
            assertEquals("third:first app", callThroughApplication(harness.context(), "app"));
            harness.source("example.EchoService", SERVICE.formatted("fourth"));
            harness.reload();
            assertEquals(4, harness.generation());
            awaitTrue("the unclaimed channel is shut down", () -> kept[0].isShutdown());
            kept[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aChannelWhoseCertificatesAreRenewedConnectsWithTheNewOnesAfterARestart() throws Exception {
        assertRenewedCertificateUsed("server", "untrusted", "trust.crt", "ca.crt");
    }

    @Test
    void aServerWhoseCertificateIsRenewedPresentsTheNewOneAfterARestart() throws Exception {
        // the certificate of a client does not name the host of the server
        assertRenewedCertificateUsed("client", "ca", "server.crt", "server.crt", "server.key", "server.key");
    }

    /**
     * Starts with a certificate the client refuses, then replaces files in place, by name, and restarts.
     */
    private void assertRenewedCertificateUsed(String firstServer, String firstTrust, String... renewed) throws Exception {
        Path certificates = Files.createDirectory(project.resolve("certificates"));
        certificate(firstServer + ".crt", certificates.resolve("server.crt"));
        certificate(firstServer + ".key", certificates.resolve("server.key"));
        certificate(firstTrust + ".crt", certificates.resolve("trust.crt"));
        Path application = Files.createDirectory(project.resolve("application"));
        try (ReloadHarness harness = ReloadHarness.inDirectory(application)) {
            properties(harness, port, Map.of(
                "grpc.server.ssl.cert-chain", "file:" + certificates.resolve("server.crt"),
                "grpc.server.ssl.private-key", "file:" + certificates.resolve("server.key"),
                "grpc.channels.echo.plaintext", "false",
                "grpc.channels.echo.ssl.trust-certificates", "file:" + certificates.resolve("trust.crt")
            ));
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, () ->
                ClientCalls.blockingUnaryCall(applicationChannel(harness.context()), Echo.UNARY, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS), "app"));
            assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode(), refused.toString());

            for (int i = 0; i < renewed.length; i += 2) {
                certificate(renewed[i + 1], certificates.resolve(renewed[i]));
            }
            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            assertEquals("second:first app", callThroughApplication(harness.context(), "app"));
        }
    }

    private static void certificate(String resource, Path file) throws IOException {
        try (InputStream certificate = GrpcReloadTest.class.getResourceAsStream("/mtls/" + resource)) {
            Files.copy(certificate, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Starts a server outside the application, whose streams stay open whatever the generations do.
     */
    private static Server otherServer(NettyServerBuilder builder) throws IOException {
        return builder
            .addService(ServerServiceDefinition.builder(Echo.SERVICE)
                .addMethod(Echo.UNARY, ServerCalls.asyncUnaryCall((request, responses) -> {
                    responses.onNext("other " + request);
                    responses.onCompleted();
                }))
                .addMethod(Echo.STREAM, ServerCalls.asyncServerStreamingCall((request, responses) -> responses.onNext("other " + request)))
                .build())
            .build()
            .start();
    }

    @Test
    void aStreamLeftOpenOnAChannelThatIsNotRetainedIsCancelledByARestart() throws Exception {
        Path certificates = Files.createDirectory(project.resolve("certificates"));
        for (String name : List.of("server.crt", "server.key", "ca.crt")) {
            certificate(name, certificates.resolve(name));
        }
        Server other = otherServer(NettyServerBuilder.forPort(0)
            .useTransportSecurity(certificates.resolve("server.crt").toFile(), certificates.resolve("server.key").toFile()));
        try (ReloadHarness harness = ReloadHarness.inDirectory(Files.createDirectory(project.resolve("application")))) {
            properties(harness, port, Map.of(
                "grpc.channels.echo.target", "dns:///localhost:" + other.getPort(),
                "grpc.channels.echo.plaintext", "false",
                "grpc.channels.echo.ssl.trust-certificates", "file:" + certificates.resolve("ca.crt")
            ));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            ManagedChannel[] first = {applicationChannel(harness.context())};
            StreamRecorder stream = openStream(first[0]);
            awaitTrue("the stream is open", () -> stream.messages.contains("other hello"));

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            awaitTrue("the channel of the stopped generation is terminated", () -> first[0].isTerminated());
            assertEquals(Status.Code.UNAVAILABLE, stream.closed.get(30, TimeUnit.SECONDS).getCode());
            assertEquals("second:other app", callThroughApplication(harness.context(), "app"));
            first[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        } finally {
            other.shutdownNow();
        }
    }

    @Test
    void aStreamLeftOpenOnARetainedChannelIsCancelledAndTheNextGenerationCallsOnTheSameChannel() throws Exception {
        Server other = otherServer(NettyServerBuilder.forPort(0));
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of("grpc.channels.echo.target", "dns:///localhost:" + other.getPort()));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.source("example.StreamClient", STREAM_CLIENT);
            harness.start();
            ManagedChannel[] kept = {applicationChannel(harness.context())};
            // listened to by a class of the application, which the open stream keeps reachable
            Map<String, Object> events = events(harness.context());
            awaitTrue("the stream is open", () -> events.containsKey("other hello"));
            assertFalse(events.containsKey("closed"));
            ManagedChannel firstGeneration = injectedChannel(harness.context());
            // wait for the channel of the generation to change and to terminate, before the restart
            assertEquals(ConnectivityState.READY, firstGeneration.getState(false));
            AtomicInteger changes = new AtomicInteger();
            firstGeneration.notifyWhenStateChanged(ConnectivityState.READY, changes::incrementAndGet);
            CountDownLatch waiting = new CountDownLatch(1);
            CompletableFuture<Boolean> terminated = CompletableFuture.supplyAsync(() -> {
                waiting.countDown();
                try {
                    return firstGeneration.awaitTermination(10, TimeUnit.MINUTES);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertTrue(waiting.await(30, TimeUnit.SECONDS));

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            // the next generation leaves no stream open
            harness.source("example.StreamClient", """
                package example;

                class StreamClient {
                }
                """);
            harness.reload();
            assertEquals(2, harness.generation());
            awaitTrue("the stream of the stopped generation is closed", () -> events.containsKey("closed"));
            assertEquals("CANCELLED", events.get("closed"));
            // told that the channel is shut down, though the kept one is not
            assertTrue(terminated.get(30, TimeUnit.SECONDS));
            awaitTrue("the change of the state is notified", () -> changes.get() > 0);
            assertEquals(ConnectivityState.SHUTDOWN, firstGeneration.getState(true));
            // the listener opens its stream again at once, which would keep the stopped generation reachable: it is
            // told that this one closed as well
            awaitTrue("the listener opened its stream again", () -> events.containsKey("reopened"));
            assertEquals("UNAVAILABLE", events.get("reopened"));
            awaitTrue("the listener opened its stream again on a direct executor", () -> events.containsKey("reopened directly"));
            assertEquals("UNAVAILABLE", events.get("reopened directly"));
            assertFalse(events.containsKey("nested"), "the listener is not called from within itself");
            // nor can what is left of the stopped generation call later, or shut the kept channel down
            StatusRuntimeException late = assertThrows(StatusRuntimeException.class, () ->
                ClientCalls.blockingUnaryCall(firstGeneration, Echo.UNARY, CallOptions.DEFAULT, "late"));
            assertEquals(Status.Code.UNAVAILABLE, late.getStatus().getCode());
            // thrown, even for an executor that outlives the generation, on which a listener could call again forever
            ClientCall<String, String> lateCall = firstGeneration.newCall(Echo.UNARY, CallOptions.DEFAULT.withExecutor(ForkJoinPool.commonPool()));
            assertThrows(StatusRuntimeException.class, () -> lateCall.start(new StreamRecorder(), new Metadata()));
            assertTrue(firstGeneration.shutdownNow().isShutdown());
            assertTrue(firstGeneration.awaitTermination(30, TimeUnit.SECONDS));
            assertEquals(1, changes.get());
            assertSame(kept[0], applicationChannel(harness.context()));
            assertFalse(kept[0].isShutdown());
            assertEquals("second:other app", callThroughApplication(harness.context(), "app"));
            kept[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        } finally {
            other.shutdownNow();
        }
    }

    @Test
    void theChannelOfAStoppedGenerationIsCollectedWhileTheRetainedOneItWatchedStaysReady() throws Exception {
        Server other = otherServer(NettyServerBuilder.forPort(0));
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of("grpc.channels.echo.target", "dns:///localhost:" + other.getPort()));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertEquals("first:other app", callThroughApplication(harness.context(), "app"));
            ManagedChannel kept = applicationChannel(harness.context());
            AtomicInteger changes = new AtomicInteger();
            WeakReference<ManagedChannel> firstGeneration = watched(harness.context(), changes);

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            awaitTrue("the change of the state is notified", () -> changes.get() == 1);
            // the kept channel still holds what it was given to run once its state changes
            assertSame(kept, applicationChannel(harness.context()));
            assertEquals(ConnectivityState.READY, kept.getState(false));
            awaitTrue("the channel of the stopped generation is collected", () -> {
                System.gc();
                return firstGeneration.get() == null;
            });
            assertEquals(ConnectivityState.READY, kept.getState(false));
            assertEquals(1, changes.get());
        } finally {
            other.shutdownNow();
        }
    }

    @Test
    void aBlockingCallOfAWatcherOfAStoppedGenerationIsRefusedWhenItsExecutorHasASingleThread() throws Exception {
        Server other = otherServer(NettyServerBuilder.forPort(0));
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of(
                "grpc.channels.echo.target", "dns:///localhost:" + other.getPort(),
                "micronaut.executors.io.type", "fixed",
                "micronaut.executors.io.n-threads", "1"
            ));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertEquals("first:other app", callThroughApplication(harness.context(), "app"));
            ManagedChannel firstGeneration = injectedChannel(harness.context());
            assertEquals(GENERATION_CHANNEL, firstGeneration.getClass().getName());
            CompletableFuture<Status.Code> refused = new CompletableFuture<>();
            // told of the shutdown on the only thread of the executor, which the call then blocks
            firstGeneration.notifyWhenStateChanged(ConnectivityState.READY, () -> {
                try {
                    ClientCalls.blockingUnaryCall(firstGeneration, Echo.UNARY, CallOptions.DEFAULT, "blocking");
                    refused.complete(Status.Code.OK);
                } catch (StatusRuntimeException e) {
                    refused.complete(e.getStatus().getCode());
                }
            });

            harness.source("example.EchoClient", CLIENT.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            assertEquals(Status.Code.UNAVAILABLE, refused.get(30, TimeUnit.SECONDS));
            assertEquals("second:other app", callThroughApplication(harness.context(), "app"));
        } finally {
            other.shutdownNow();
        }
    }

    /**
     * Watches the channel of the running generation, without a reference to it left on the stack of the test.
     */
    private static WeakReference<ManagedChannel> watched(ApplicationContext context, AtomicInteger changes) {
        ManagedChannel injected = injectedChannel(context);
        assertEquals(GENERATION_CHANNEL, injected.getClass().getName());
        injected.notifyWhenStateChanged(ConnectivityState.READY, changes::incrementAndGet);
        return new WeakReference<>(injected);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> events(ApplicationContext context) {
        return (Map<String, Object>) invoke(bean(context, "example.StreamClient"), "events");
    }

    @Test
    void aChannelIsShutDownWhenTheNextGenerationInjectsNoneAtAll() throws Exception {
        // a server outside the application, which leaves a stream open whatever the generations do
        Server other = otherServer(NettyServerBuilder.forPort(0));
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of("grpc.channels.echo.target", "dns:///localhost:" + other.getPort()));
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertEquals("first:other app", callThroughApplication(harness.context(), "app"));
            ManagedChannel[] kept = {applicationChannel(harness.context())};

            // nothing of the next generation asks for a channel, so that it does not create the factory of the channels
            harness.source("example.EchoClient", """
                package example;

                @jakarta.inject.Singleton
                public class EchoClient {
                }
                """);
            harness.reload();
            assertEquals(2, harness.generation());
            // opened now, as the calls of the first generation were closed with it
            StreamRecorder stream = openStream(kept[0]);
            awaitTrue("the stream is open", () -> stream.messages.contains("other hello"));
            harness.source("example.EchoService", SERVICE.formatted("third"));
            harness.reload();
            assertEquals(3, harness.generation());
            // the stream is cancelled rather than left to keep the connection open
            awaitTrue("the channel the second generation did not use is terminated", () -> kept[0].isTerminated());
            assertEquals(Status.Code.UNAVAILABLE, stream.closed.get(30, TimeUnit.SECONDS).getCode());
            kept[0] = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        } finally {
            other.shutdownNow();
        }
    }

    @Test
    void aStreamOfTheStoppedGenerationIsClosedAndTheNextOneServesANewStream() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            // the stream keeps the stopping generation waiting this long
            properties(harness, port, Map.of("grpc.server.await-termination", "3s"));
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.start();
            StreamRecorder stream = openStream();
            awaitTrue("the stream is open", () -> stream.messages.contains("first hello"));

            AtomicReference<?> serving = serving(harness.context());
            AtomicBoolean reloaded = new AtomicBoolean();

            harness.source("example.EchoService", SERVICE.formatted("second"));
            // a call made while the stopping generation waits for the stream waits for the next generation: it is made
            // once the kept server no longer serves the stopping generation, and before the reload finished
            CompletableFuture<String> during = CompletableFuture.supplyAsync(() -> {
                awaitUnchecked("the stopping generation drains its calls", () -> serving.get() == null || reloaded.get());
                assertFalse(reloaded.get(), "the call is made while the stopping generation drains its calls");
                return call("hello");
            });
            harness.reload();
            reloaded.set(true);
            assertEquals(2, harness.generation());

            // the stream the stopped generation served could not finish within the drain: it is closed, so that
            // nothing of that generation stays reachable, and the client may call again
            Status status = stream.closed.get(30, TimeUnit.SECONDS);
            assertEquals(Status.Code.UNAVAILABLE, status.getCode(), status.toString());
            assertEquals("second hello", call("hello"));
            assertEquals("second hello", during.get(30, TimeUnit.SECONDS));

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aServiceChangedInPlaceAnswersOnTheSameServer() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.CountingInterceptor", SERVER_INTERCEPTOR.formatted("first"));
            harness.start();
            assertEquals("first hello", call("hello"));
            Object service = bean(harness.context(), "example.EchoService");
            Object interceptor = bean(harness.context(), "example.CountingInterceptor");
            Server server = harness.context().getBean(GrpcEmbeddedServer.class).getServer();
            // a stream the replaced service keeps open
            StreamRecorder replacedStream = openStream();
            awaitTrue("the stream is open", () -> replacedStream.messages.contains("first hello"));

            changedInPlace(harness, "example.EchoService");

            assertEquals(1, harness.generation(), "the application did not restart");
            assertNotSame(service, bean(harness.context(), "example.EchoService"), "the service bean is recreated");
            assertSame(interceptor, bean(harness.context(), "example.CountingInterceptor"), "an unchanged interceptor is kept");
            assertSame(server, harness.context().getBean(GrpcEmbeddedServer.class).getServer());
            assertEquals("first hello", call("hello"));
            // the recreated service is the one registered: a stream opened now is counted by it
            StreamRecorder stream = openStream();
            awaitTrue("the recreated service serves the stream", () -> streams(bean(harness.context(), "example.EchoService")) == 1);
            assertEquals(1, streams(service), "the replaced service serves its own stream only");
            assertFalse(replacedStream.closed.isDone(), "the stream of the replaced service goes on");
            service = null;

            changedInPlace(harness, "example.CountingInterceptor");
            assertNotSame(interceptor, bean(harness.context(), "example.CountingInterceptor"), "the interceptor bean is recreated");
            assertEquals("first hello", call("hello"));
            assertEquals(List.of("first Unary"), received(harness.context(), "example.CountingInterceptor"));

            // a restart closes the streams of the generation that stops, and of the services it replaced in place
            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            assertEquals(Status.Code.UNAVAILABLE, replacedStream.closed.get(30, TimeUnit.SECONDS).getCode());
            assertEquals(Status.Code.UNAVAILABLE, stream.closed.get(30, TimeUnit.SECONDS).getCode());
            assertEquals("second hello", call("hello"));
            interceptor = null;
            server = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aServiceChangedInPlaceHasItsRecreationRefusedForARestartWhenTheServerIsNotRetained() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.CountingInterceptor", SERVER_INTERCEPTOR.formatted("first"));
            harness.source("example.CountingTransportFilter", TRANSPORT_FILTER);
            harness.start();
            assertEquals("first hello", call("hello"));
            Object service = bean(harness.context(), "example.EchoService");
            GrpcEmbeddedServer embedded = harness.context().getBean(GrpcEmbeddedServer.class);
            Server[] server = {embedded.getServer()};
            long refused = refusedRecreations(harness.context());

            changedInPlace(harness, "example.EchoService");

            // the server is the generation's own: the recreation of the service its running embedded server received
            // is refused, and counted for the development runtime, which restarts the application instead; nothing
            // is stopped or built again meanwhile
            assertTrue(refusedRecreations(harness.context()) > refused, "the recreation is refused, for a restart");
            assertSame(service, bean(harness.context(), "example.EchoService"), "the running service is kept");
            assertSame(embedded, harness.context().getBean(GrpcEmbeddedServer.class));
            assertTrue(embedded.isRunning(), "the embedded server still runs");
            assertSame(server[0], embedded.getServer());
            assertFalse(server[0].isShutdown(), "the server of the generation still serves");
            assertEquals("first hello", call("hello"));
            // the interceptor was applied to the server once
            assertEquals(List.of("first Unary", "first Unary"), received(harness.context(), "example.CountingInterceptor"));
            service = null;
            embedded = null;
            server[0] = null;
        }
    }

    private static long refusedRecreations(ApplicationContext context) {
        return ((DefaultBeanContext) context).refusedRecreations();
    }

    @Test
    void aServiceThatCannotBeRecreatedInPlaceIsNoLongerServed() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first").replace(
                "    @Override\n    public ServerServiceDefinition bindService() {",
                """
                    public EchoService(@io.micronaut.context.annotation.Value("${echo.fail:false}") boolean fail) {
                        if (fail) {
                            throw new IllegalStateException("The replacement cannot be created");
                        }
                    }

                    @Override
                    public ServerServiceDefinition bindService() {"""));
            harness.start();
            assertEquals("first hello", call("hello"));
            StreamRecorder stream = openStream();
            awaitTrue("the stream is open", () -> stream.messages.contains("first hello"));
            AtomicReference<?> serving = serving(harness.context());

            // the replacement fails as it is created: the failure is reported by the context, which goes on
            harness.context().getEnvironment().addPropertySource(PropertySource.of("failing", Map.of("echo.fail", "true")));
            changedInPlace(harness, "example.EchoService");

            // the kept server no longer serves the services of the generation, which may be destroyed, and the stream
            // they served is closed once drained
            assertEquals(1, harness.generation(), "the application did not restart");
            assertNull(serving.get(), "the kept server serves no generation");
            assertEquals(Status.Code.UNAVAILABLE, stream.closed.get(30, TimeUnit.SECONDS).getCode());

            // a restart serves the next generation on the kept server
            harness.source("example.EchoService", SERVICE.formatted("second"));
            harness.reload();
            assertEquals(2, harness.generation());
            assertEquals("second hello", call("hello"));
            serving = null;

            ReloadTck.assertRetiredGenerationsCollected(harness);
        }
    }

    @Test
    void aFullRefreshThatChangesTheConfigurationReleasesTheServerAndTheChannel() throws Exception {
        try (ReloadHarness harness = ReloadHarness.inDirectory(project)) {
            properties(harness, port, Map.of());
            harness.source("example.EchoService", SERVICE.formatted("first"));
            harness.source("example.EchoClient", CLIENT.formatted("first"));
            harness.start();
            assertEquals("first:first app", callThroughApplication(harness.context(), "app"));
            ApplicationContext context = harness.context();
            ConfigurationRefresher refresher = context.getBean(ConfigurationRefresher.class);

            // a full refresh that leaves the configuration as it was keeps what is retained
            assertEquals(0, restartsRequested(refresher.refreshAll()));

            // one that changes the configuration of the channels releases them, and leaves the server: the channels
            // watch grpc.client and grpc.channels, and each watch asks for a restart
            context.getEnvironment().addPropertySource(PropertySource.of("channels",
                Map.of("grpc.channels.echo.max-inbound-message-size", "1048576")));
            long channels = restartsRequested(refresher.refreshAll());
            assertTrue(channels > 0, "the channels ask for a restart");

            // one that changes the configuration of the server releases it too
            context.getEnvironment().addPropertySource(PropertySource.of("server",
                Map.of("grpc.server.max-inbound-message-size", "1048576")));
            assertEquals(channels + 1, restartsRequested(refresher.refreshAll()), "the server asks for a restart as well");
            context = null;
            refresher = null;
        }
    }

    private static long restartsRequested(RefreshResult result) {
        return result.outcomes().stream().filter(outcome -> outcome == ReloadingConfigurationWatcher.Outcome.REQUIRES_RESTART).count();
    }

    /**
     * The generation the kept server serves, as the development runtime holds it.
     */
    private static AtomicReference<?> serving(ApplicationContext context) {
        Object holder = bean(context, SERVER_HOLDER);
        try {
            Field current = holder.getClass().getDeclaredField("current");
            current.setAccessible(true);
            return (AtomicReference<?>) current.get(holder);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot read the generation " + holder + " serves", e);
        }
    }

    private static void awaitUnchecked(String what, BooleanSupplier condition) {
        try {
            awaitTrue(what, condition);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting until " + what, e);
        }
    }

    private StreamRecorder openStream() {
        return openStream(channel());
    }

    private static StreamRecorder openStream(ManagedChannel channel) {
        StreamRecorder stream = new StreamRecorder();
        ClientCall<String, String> call = channel.newCall(Echo.STREAM, CallOptions.DEFAULT);
        call.start(stream, new Metadata());
        call.sendMessage("hello");
        call.halfClose();
        call.request(Integer.MAX_VALUE);
        return stream;
    }

    private String call(String request) {
        return ClientCalls.blockingUnaryCall(channel(), Echo.UNARY, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS), request);
    }

    private ManagedChannel channel() {
        if (channel == null) {
            channel = NettyChannelBuilder.forAddress("localhost", port).usePlaintext().build();
        }
        return channel;
    }

    /**
     * Writes the configuration of the application: the server on a free port, and a channel to it.
     *
     * @param harness The harness
     * @return The port
     */
    static int properties(ReloadHarness harness) {
        int port = SocketUtils.findAvailableTcpPort();
        properties(harness, port, Map.of());
        return port;
    }

    private static void properties(ReloadHarness harness, int port, Map<String, String> extra) {
        configuration(port, extra).forEach(harness::property);
    }

    private static Map<String, String> configuration(int port, Map<String, String> extra) {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("grpc.server.port", String.valueOf(port));
        // a stream left open delays a restart by this much at most
        properties.put("grpc.server.await-termination", "1s");
        properties.put("grpc.channels.echo.target", "dns:///localhost:" + port);
        properties.put("grpc.channels.echo.plaintext", "true");
        properties.putAll(extra);
        if (extra.containsKey("grpc.channels.echo.address")) {
            // a channel to an address has no target, which the builder would prefer
            properties.remove("grpc.channels.echo.target");
        }
        return properties;
    }

    private static String propertiesText(int port, Map<String, String> extra) {
        StringBuilder text = new StringBuilder();
        configuration(port, extra).forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
        return text.toString();
    }

    /**
     * Tells the running generation that a class was redefined in place, as the development runtime does after it
     * redefined the class. The context is not kept: a reference to it would keep the generation reachable.
     */
    private static void changedInPlace(ReloadHarness harness, String className) {
        ApplicationContext context = harness.context();
        context.publishEvent(new ClassChangeEvent(GrpcReloadTest.class, Set.of(), context.getClassLoader(),
            List.of(new ClassChange(className, ClassChange.Kind.MODIFIED)), ReloadStrategy.RELOAD));
    }

    private static void assertReloaderPresent(ApplicationContext context) {
        // the bean that follows the changes exists in development mode only
        String reloader = "io.micronaut.grpc.server.DevelopmentGrpcReloader";
        assertTrue(context.containsBean(type(context, reloader)), reloader);
    }

    /**
     * The channel the client of the application calls on: the kept one, when the client was given a channel of its
     * generation on it.
     */
    private static ManagedChannel applicationChannel(ApplicationContext context) {
        ManagedChannel injected = injectedChannel(context);
        if (!injected.getClass().getName().equals(GENERATION_CHANNEL)) {
            return injected;
        }
        try {
            Field kept = injected.getClass().getDeclaredField("kept");
            kept.setAccessible(true);
            return (ManagedChannel) kept.get(injected);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot read the kept channel of " + injected, e);
        }
    }

    private static ManagedChannel injectedChannel(ApplicationContext context) {
        return (ManagedChannel) invoke(bean(context, "example.EchoClient"), "channel");
    }

    private static String callThroughApplication(ApplicationContext context, String request) {
        Object client = bean(context, "example.EchoClient");
        try {
            return (String) client.getClass().getMethod("call", String.class).invoke(client, request);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot call through " + client, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> received(ApplicationContext context, String className) {
        return (List<String>) invoke(bean(context, className), "received");
    }

    private static int streams(Object service) {
        return (Integer) invoke(service, "streams");
    }

    private static Object bean(ApplicationContext context, String className) {
        return context.getBean(type(context, className));
    }

    private static Object invoke(Object bean, String method) {
        try {
            return bean.getClass().getMethod(method).invoke(bean);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot invoke " + method + " of " + bean, e);
        }
    }

    private static Class<?> type(ApplicationContext context, String className) {
        try {
            return Class.forName(className, true, context.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new AssertionError(className + " is not on the classpath", e);
        }
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting until " + what);
            }
            Thread.sleep(50);
        }
    }

    /**
     * Records what a stream receives and how it closes.
     */
    private static final class StreamRecorder extends ClientCall.Listener<String> {
        final List<String> messages = new java.util.concurrent.CopyOnWriteArrayList<>();
        final CompletableFuture<Status> closed = new CompletableFuture<>();

        @Override
        public void onMessage(String message) {
            messages.add(message);
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
            closed.complete(status);
        }
    }
}
