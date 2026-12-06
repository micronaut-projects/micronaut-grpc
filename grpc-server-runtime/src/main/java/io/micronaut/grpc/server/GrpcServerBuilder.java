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

import java.util.List;
import java.util.concurrent.Executor;

import io.grpc.BindableService;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServerTransportFilter;
import io.grpc.protobuf.services.HealthStatusManager;
import io.micronaut.context.BeanContext;
import io.micronaut.context.annotation.Bean;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.exceptions.ConfigurationException;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.order.OrderUtil;
import io.micronaut.core.util.CollectionUtils;
import io.micronaut.grpc.server.health.HealthStatusManagerContainer;
import io.micronaut.inject.qualifiers.Qualifiers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Constructs the {@link ServerBuilder} instance. Here to allow extensions via a {@link io.micronaut.context.event.BeanCreatedEventListener} for {@link ServerBuilder}.
 *
 * @author graemerocher
 * @since 1.0
 */
@Factory
public class GrpcServerBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(GrpcServerBuilder.class);
    @Nullable
    private final HealthStatusManagerContainer healthStatusManagerContainer;
    @Nullable
    private final BeanContext beanContext;

    /**
     * Constructs the {@link ServerBuilder} instance.
     *
     * @param healthStatusManagerContainer if enabled, inject a GRPC health status manager.
     */
    public GrpcServerBuilder(@Nullable HealthStatusManagerContainer healthStatusManagerContainer) {
        this(healthStatusManagerContainer, null);
    }

    /**
     * Constructs the {@link ServerBuilder} instance.
     *
     * @param healthStatusManagerContainer if enabled, inject a GRPC health status manager.
     * @param beanContext The bean context
     */
    @Inject
    public GrpcServerBuilder(@Nullable HealthStatusManagerContainer healthStatusManagerContainer,
                             BeanContext beanContext) {
        this.healthStatusManagerContainer = healthStatusManagerContainer;
        this.beanContext = beanContext;
    }

    /**
     * The server builder instance.
     *
     * @param configuration The configuration
     * @param serviceList The bindable services
     * @param interceptors The server interceptors
     * @param serverTransportFilters The server transport filters
     * @param serverServiceDefinitions The server service definitions
     *
     * @return The builder
     */
    @Bean
    @Singleton
    protected ServerBuilder<?> serverBuilder(GrpcServerConfiguration configuration,
                                             @Nullable List<BindableService> serviceList,
                                             @Nullable List<ServerInterceptor> interceptors,
                                             @Nullable List<ServerTransportFilter> serverTransportFilters,
                                             @Nullable List<ServerServiceDefinition> serverServiceDefinitions) {
        ServerBuilder<?> serverBuilder = configuration.getServerBuilder();
        configureServerBuilder(serverBuilder, configuration, serviceList, interceptors, serverTransportFilters, serverServiceDefinitions);
        return serverBuilder;
    }

    /**
     * Configures the server builder with the service beans declared in the context.
     *
     * @param serverBuilder The server builder
     * @param configuration The server configuration
     * @param serviceList The bindable services
     * @param interceptors The server interceptors
     * @param serverTransportFilters The server transport filters
     * @param serverServiceDefinitions The server service definitions
     */
    protected void configureServerBuilder(ServerBuilder<?> serverBuilder,
                                          GrpcServerConfiguration configuration,
                                          @Nullable List<BindableService> serviceList,
                                          @Nullable List<ServerInterceptor> interceptors,
                                          @Nullable List<ServerTransportFilter> serverTransportFilters,
                                          @Nullable List<ServerServiceDefinition> serverServiceDefinitions) {
        if (adoptedByReloader(serverBuilder, configuration, serverTransportFilters)) {
            return;
        }
        configuration.getExecutor().ifPresent(executorName -> configureExecutor(serverBuilder, executorName));
        if (healthStatusManagerContainer != null) {
            HealthStatusManager healthStatusManager = healthStatusManagerContainer.getHealthStatusManager();
            if (LOG.isDebugEnabled()) {
                LOG.debug("Adding health status manager {}", healthStatusManager);
            }
            serverBuilder.addService(healthStatusManager.getHealthService());
        }
        if (CollectionUtils.isNotEmpty(serviceList)) {
            for (BindableService serviceBean : serviceList) {
                serverBuilder.addService(serviceBean);
            }
        }

        if (CollectionUtils.isNotEmpty(interceptors)) {
            OrderUtil.reverseSort(interceptors);
            for (ServerInterceptor i : interceptors) {
                serverBuilder.intercept(i);
            }
        }

        if (CollectionUtils.isNotEmpty(serverTransportFilters)) {
            for (ServerTransportFilter i : serverTransportFilters) {
                serverBuilder.addTransportFilter(i);
            }
        }
        if (CollectionUtils.isNotEmpty(serverServiceDefinitions)) {
            serverBuilder.addServices(serverServiceDefinitions);
        }
    }

    /**
     * The reloader exists in development mode only: the server it keeps across restarts serves the services,
     * interceptors and executor of each generation in turn, rather than being built with those of the first.
     *
     * @return Whether the reloader prepared the builder, which must then be given nothing more
     */
    private boolean adoptedByReloader(ServerBuilder<?> serverBuilder,
                                      GrpcServerConfiguration configuration,
                                      @Nullable List<ServerTransportFilter> serverTransportFilters) {
        DevelopmentGrpcReloader reloader = beanContext == null ? null : beanContext.findBean(DevelopmentGrpcReloader.class).orElse(null);
        return reloader != null && reloader.adopt(serverBuilder, configuration, serverTransportFilters);
    }

    private void configureExecutor(ServerBuilder<?> serverBuilder, String executorName) {
        if (beanContext == null) {
            throw new ConfigurationException("A BeanContext is required to resolve the executor bean named [" + executorName + "]");
        }
        Executor executor = beanContext.findBean(Executor.class, Qualifiers.byName(executorName))
            .orElseThrow(() -> new ConfigurationException("No executor bean named [" + executorName + "] is available"));
        serverBuilder.executor(executor);
    }
}
