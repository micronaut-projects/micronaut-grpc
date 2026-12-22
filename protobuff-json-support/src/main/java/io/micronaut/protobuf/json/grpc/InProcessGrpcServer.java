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
package io.micronaut.protobuf.json.grpc;

import io.grpc.BindableService;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.http.HttpHeaders;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * An in-process gRPC server built from the same service and interceptor beans as the application's gRPC server. HTTP
 * endpoints call gRPC methods through it, so that the interceptors, such as those that authenticate and authorize
 * calls, apply to them as well. It starts when the first bean that needs it is created.
 *
 * @since 5.3.0
 */
@Internal
@Singleton
public final class InProcessGrpcServer implements AutoCloseable {

    /**
     * HTTP headers that are not forwarded as gRPC metadata.
     */
    private static final Set<String> EXCLUDED_HEADERS = Set.of(
        "host", "connection", "content-length", "content-type", "transfer-encoding", "te", "upgrade", "keep-alive",
        "accept-encoding", "expect", "http2-settings", "proxy-connection", "user-agent");

    private final List<ServerServiceDefinition> services;
    private final Server server;
    private final ManagedChannel channel;

    InProcessGrpcServer(List<BindableService> bindableServices,
                        List<ServerServiceDefinition> definitions,
                        List<ServerInterceptor> interceptors,
                        @Named(TaskExecutors.BLOCKING) ExecutorService executor) {
        // Of several services with the same name, the last one is used. The order is that of the application's gRPC server.
        Map<String, ServerServiceDefinition> byName = new LinkedHashMap<>();
        for (BindableService service : bindableServices) {
            ServerServiceDefinition definition = service.bindService();
            byName.put(definition.getServiceDescriptor().getName(), definition);
        }
        for (ServerServiceDefinition definition : definitions) {
            byName.put(definition.getServiceDescriptor().getName(), definition);
        }
        this.services = List.copyOf(byName.values());

        String name = "micronaut-grpc-in-process-" + UUID.randomUUID();
        InProcessServerBuilder builder = InProcessServerBuilder.forName(name).executor(executor);
        List<ServerInterceptor> ordered = new ArrayList<>(interceptors);
        OrderUtil.reverseSort(ordered);
        for (ServerServiceDefinition definition : services) {
            builder.addService(ServerInterceptors.intercept(definition, ordered));
        }
        try {
            this.server = builder.build().start();
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to start the in-process gRPC server", e);
        }
        this.channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }

    /**
     * @return The definitions of the application's gRPC services, without interceptors
     */
    public List<ServerServiceDefinition> services() {
        return services;
    }

    /**
     * Returns a channel for a call made on behalf of an HTTP request.
     *
     * @param headers The headers of the HTTP request, sent as gRPC metadata except for hop-by-hop headers, including
     *                those named by {@code Connection}, transport headers, {@code grpc-*} headers and binary ({@code -bin}) headers
     * @return The channel to the in-process server
     */
    public Channel channel(HttpHeaders headers) {
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata(headers)));
    }

    @Override
    @PreDestroy
    public void close() {
        channel.shutdownNow();
        server.shutdownNow();
        try {
            server.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Metadata metadata(HttpHeaders headers) {
        Metadata metadata = new Metadata();
        Set<String> connectionOptions = connectionOptions(headers);
        for (String name : headers.names()) {
            String key = name.toLowerCase(Locale.ROOT);
            if (EXCLUDED_HEADERS.contains(key) || connectionOptions.contains(key) || key.startsWith(":") || key.startsWith("grpc-") || key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                continue;
            }
            Metadata.Key<String> metadataKey;
            try {
                metadataKey = Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER);
            } catch (IllegalArgumentException e) {
                continue;
            }
            for (String value : headers.getAll(name)) {
                metadata.put(metadataKey, value);
            }
        }
        return metadata;
    }

    /**
     * @return The lower case names of the headers that the {@code Connection} header declares as hop-by-hop
     */
    private static Set<String> connectionOptions(HttpHeaders headers) {
        Set<String> options = new HashSet<>();
        for (String value : headers.getAll(HttpHeaders.CONNECTION)) {
            for (String option : value.split(",")) {
                options.add(option.trim().toLowerCase(Locale.ROOT));
            }
        }
        return options;
    }
}
