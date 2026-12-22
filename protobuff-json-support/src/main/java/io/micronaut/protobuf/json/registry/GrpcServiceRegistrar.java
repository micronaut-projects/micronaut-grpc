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
package io.micronaut.protobuf.json.registry;

import io.grpc.BindableService;
import io.grpc.MethodDescriptor;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.processor.ExecutableMethodProcessor;
import io.micronaut.core.annotation.Experimental;
import io.micronaut.grpc.annotation.GrpcRestJsonExposed;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.ExecutableMethod;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * The {@code GrpcServiceRegistrar} is responsible for processing methods annotated with
 * {@code @GrpcRestJsonExposed} during application startup and registering them with the
 * {@link GrpcServiceRegistry}. This enables gRPC methods to be invoked via JSON over REST.
 * <br/>
 * This class implements the {@link ExecutableMethodProcessor} interface for the
 * {@code @GrpcRestJsonExposed} annotation and ensures that the annotated methods are
 * identified and registered.
 * <br/>
 * The registrar operates at startup to facilitate the integration of gRPC services
 * with REST-based clients by leveraging JSON payloads.
 * <br/>
 * It uses the {@link GrpcServiceRegistry} to maintain a mapping of registered methods.
 * <br/>
 * Annotations:
 * - {@code @Singleton}: Indicates that this class is a singleton within the application context.
 * - {@code @Experimental}: Denotes that the class features experimental functionality
 *   and may be prone to modifications in future versions.
 * <br/>
 * Constructor:
 * - Requires a {@code GrpcServiceRegistry} instance for method registration.
 * <br/>
 * Logging:
 * - Maintains an internal logger to track the registration process of gRPC methods.
 */
@Singleton
@Experimental
public class GrpcServiceRegistrar implements ExecutableMethodProcessor<GrpcRestJsonExposed> {

    private static final Logger LOG = LoggerFactory.getLogger(GrpcServiceRegistrar.class);
    private final GrpcServiceRegistry registry;
    private final @Nullable ApplicationContext applicationContext;

    /**
     * Creates a registrar that registers methods without their gRPC descriptors, so they are only available via JSON.
     *
     * @param registry The registry
     * @deprecated Use {@link #GrpcServiceRegistrar(GrpcServiceRegistry, ApplicationContext)} instead.
     */
    @Deprecated(since = "5.3.0")
    public GrpcServiceRegistrar(GrpcServiceRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "GrpcServiceRegistry cannot be null");
        this.applicationContext = null;
    }

    /**
     * @param registry The registry
     * @param applicationContext The application context, used to read the gRPC descriptors of the services
     * @since 5.3.0
     */
    @Inject
    public GrpcServiceRegistrar(GrpcServiceRegistry registry,
                                ApplicationContext applicationContext) {
        this.registry = Objects.requireNonNull(registry, "GrpcServiceRegistry cannot be null");
        this.applicationContext = Objects.requireNonNull(applicationContext, "ApplicationContext cannot be null");
    }

    /**
     * Processes a bean definition and its executable method annotated with {@code @GrpcRestJsonExposed}.
     * Registers the annotated gRPC method with the {@link GrpcServiceRegistry}, enabling the method
     * to be invoked via JSON over REST.
     *
     * @param beanDefinition the bean definition containing the gRPC service class where the method is defined
     * @param method the executable method annotated with {@code @GrpcRestJsonExposed} to be registered
     * @param <B> type parameter annotation
     */
    @Override
    public <B> void process(BeanDefinition<B> beanDefinition, ExecutableMethod<B, ?> method) {
        if (applicationContext == null) {
            LOG.info("Registering gRPC JSON-exposed method '{}' from bean '{}'",
                method.getMethodName(), beanDefinition.getBeanType().getSimpleName());
            registry.register(beanDefinition.getBeanType(), method.getMethodName(), method);
            return;
        }
        Object bean = applicationContext.getBean(beanDefinition.getBeanType());
        if (!(bean instanceof BindableService service)) {
            throw new IllegalStateException(
                "Bean " + beanDefinition.getBeanType().getSimpleName() +
                    " must implement BindableService to use @GrpcRestJsonExposed"
            );
        }
        MethodDescriptor<?, ?> methodDescriptor = service.bindService()
            .getMethods()
            .stream()
            .map(definition -> definition.getMethodDescriptor())
            .filter(descriptor -> matchesMethodName(method.getMethodName(), descriptor))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("No gRPC MethodDescriptor found for " +
                beanDefinition.getBeanType().getSimpleName() + "." + method.getMethodName()));
        LOG.info("Registering gRPC JSON-exposed method '{}' from bean '{}'",
            method.getMethodName(), beanDefinition.getBeanType().getSimpleName());
        registry.register(beanDefinition.getBeanType(), method.getMethodName(), method, methodDescriptor);
    }

    private boolean matchesMethodName(String executableMethodName, MethodDescriptor<?, ?> descriptor) {
        return executableMethodName.equals(descriptor.getBareMethodName()) ||
            isGeneratedMethodName(executableMethodName, descriptor.getBareMethodName());
    }

    /**
     * Whether a Java method name is the one that the grpc-java compiler plugin generates for a protobuf method: the
     * first letter is lower case, each underscore is removed and the letter after it is upper case, and names that are
     * Java keywords end with an underscore.
     */
    private static boolean isGeneratedMethodName(String javaName, @Nullable String protobufName) {
        if (protobufName == null || protobufName.isEmpty()) {
            return false;
        }
        StringBuilder name = new StringBuilder(protobufName.length());
        name.append(toLowerCase(protobufName.charAt(0)));
        boolean afterUnderscore = false;
        for (int i = 1; i < protobufName.length(); i++) {
            char c = protobufName.charAt(i);
            if (c == '_') {
                afterUnderscore = true;
            } else {
                name.append(afterUnderscore ? toUpperCase(c) : c);
                afterUnderscore = false;
            }
        }
        // The only names generated with a trailing underscore are the keywords.
        return javaName.contentEquals(name) || javaName.equals(name + "_");
    }

    private static char toLowerCase(char c) {
        return c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c;
    }

    private static char toUpperCase(char c) {
        return c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c;
    }
}
