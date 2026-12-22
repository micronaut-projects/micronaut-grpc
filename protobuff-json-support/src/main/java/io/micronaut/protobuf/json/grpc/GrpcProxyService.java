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

import com.google.protobuf.Message;
import io.grpc.MethodDescriptor;
import io.grpc.stub.StreamObserver;
import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.exceptions.HttpStatusException;
import io.micronaut.inject.ExecutableMethod;
import io.micronaut.protobuf.json.ProtobufJsonTranscoder;
import io.micronaut.protobuf.json.GrpcJsonConfiguration;
import io.micronaut.protobuf.json.exception.GrpcInvocationException;
import io.micronaut.protobuf.json.exception.MethodNotFoundException;
import io.micronaut.protobuf.json.exception.ProtobufTranscodingException;
import io.micronaut.protobuf.json.exception.ServiceNotFoundException;
import io.micronaut.protobuf.json.registry.GrpcServiceRegistry;
import jakarta.inject.Singleton;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A service responsible for enabling interaction with gRPC methods through a JSON-based interface.
 * This class facilitates the invocation of gRPC methods by handling tasks such as locating the appropriate
 * service and method, converting JSON request payloads into Protobuf messages, executing the gRPC call reflectively,
 * and then transforming the Protobuf response(s) back into a JSON format for the consumer.
 * It supports unary and server-streaming responses. For streaming responses, it returns a JSON array.
 * <br/>
 * Responsibilities:
 * - Resolves the gRPC service and method metadata through the {@link GrpcServiceRegistry}.
 * - Manages the lifecycle of gRPC service beans within the application, utilizing the {@link ApplicationContext}.
 * - Coordinates JSON-to-Protobuf and Protobuf-to-JSON transformations via the {@link ProtobufJsonTranscoder}.
 * <br/>
 * This service is primarily designed to make it easier to expose gRPC methods for external clients
 * and bridge the gap between JSON REST interfaces and Protobuf-based gRPC method implementations.
 * <br/>
 * Thread Safety:
 * - Instances of this class are effectively singletons, managed by the application framework.
 * - While the class itself does not explicitly manage threading, it relies on thread-safe components
 * like {@link GrpcServiceRegistry} for service and method lookups. Asynchronous gRPC calls use internal
 * gRPC threading and synchronization primitives (like CountDownLatch) are used here.
 * <br/>
 * Exceptions:
 * - {@link MethodNotFoundException}: Thrown when a specific method cannot be found in the given service.
 * - {@link ServiceNotFoundException}: Thrown when a service is not registered or managed in the application context.
 * - {@link ProtobufTranscodingException}: Thrown for errors during JSON-Protobuf serialization or deserialization.
 * - {@link GrpcInvocationException}: Thrown when gRPC method invocation fails, or a timeout occurs.
 */
@Singleton
public class GrpcProxyService {
    private static final Logger LOG = LoggerFactory.getLogger(GrpcProxyService.class);
    private static final long GRPC_CALL_TIMEOUT_SECONDS = 10;
    private static final int DEFAULT_MAX_RESPONSE_MESSAGES = 10_000;
    private static final long DEFAULT_MAX_RESPONSE_BYTES = 16L * 1024 * 1024;

    private final GrpcServiceRegistry registry;
    private final ApplicationContext context;
    private final ProtobufJsonTranscoder transcoder;
    private final int maxResponseMessages;
    private final long maxResponseBytes;

    /**
     * Creates a proxy service using the configured streaming response limits.
     *
     * @param registry gRPC service registry
     * @param context application context
     * @param transcoder protobuf JSON transcoder
     * @param configuration JSON proxy configuration
     * @since 5.1.0
     */
    @Inject
    public GrpcProxyService(GrpcServiceRegistry registry,
                            ApplicationContext context,
                            ProtobufJsonTranscoder transcoder,
                            GrpcJsonConfiguration configuration) {
        this(registry, context, transcoder, configuration.getMaxResponseMessages(), configuration.getMaxResponseBytes());
    }

    private GrpcProxyService(GrpcServiceRegistry registry,
                             ApplicationContext context,
                             ProtobufJsonTranscoder transcoder,
                             int maxResponseMessages,
                             long maxResponseBytes) {
        this.registry = registry;
        this.context = context;
        this.transcoder = transcoder;
        this.maxResponseMessages = maxResponseMessages;
        this.maxResponseBytes = maxResponseBytes;
    }

    /**
     *
     * @param registry gRPC service registry
     * @param context application context
     * @param transcoder protobuf JSON transcoder
     * @deprecated Use {@link #GrpcProxyService(GrpcServiceRegistry, ApplicationContext, ProtobufJsonTranscoder, GrpcJsonConfiguration)} instead.
     */
    @Deprecated(forRemoval = true, since = "5.1.0")
    public GrpcProxyService(GrpcServiceRegistry registry,
                            ApplicationContext context,
                            ProtobufJsonTranscoder transcoder) {
        this(registry, context, transcoder, DEFAULT_MAX_RESPONSE_MESSAGES, DEFAULT_MAX_RESPONSE_BYTES);
    }

    /**
     * Invokes a specified gRPC method on a service and converts the Protobuf response(s) to a JSON string.
     * This method handles locating the gRPC method, converting the JSON request to a Protobuf message,
     * invoking the method reflectively, and transforming the Protobuf response(s) back to JSON format.
     * If the gRPC method returns a single message (unary), a single JSON object string is returned.
     * If the gRPC method returns multiple messages (server streaming), a JSON array string is returned,
     * where each element is the JSON representation of a message.
     *
     * @param serviceName The name of the gRPC service containing the method. Must not be null or empty.
     * @param methodName The name of the gRPC method to invoke within the service. Must not be null or empty.
     * @param jsonRequest A JSON string representing the request payload. Must not be null or empty.
     * @return A JSON string representation of the Protobuf response(s). For unary calls, it's a JSON object.
     * For streaming calls, it's a JSON array of objects. Never null (returns "[]" for empty streams).
     * @throws MethodNotFoundException If the specified method cannot be found in the gRPC service.
     * @throws ServiceNotFoundException If the specified service cannot be located in the context.
     * @throws ProtobufTranscodingException If there is an error in converting JSON to or from Protobuf.
     * @throws GrpcInvocationException If the invocation of the gRPC method fails or times out.
     */
    public String invokeGrpcMethod(String serviceName, String methodName, String jsonRequest) {
        ExecutableMethod<?, ?> grpcMethod = resolveGrpcMethod(serviceName, methodName);
        Message requestMessage = transcoder.fromJson(jsonRequest, resolveRequestType(grpcMethod));
        return toJson(invoke(serviceName, grpcMethod, requestMessage));
    }

    /**
     * Invokes a gRPC method, identified by its protobuf names, using a protobuf request.
     *
     * @param serviceName The fully qualified protobuf service name, for example {@code helloworld.Greeter}.
     * @param methodName The protobuf method name, for example {@code SayHello}.
     * @param requestMessage The protobuf request.
     * @return The protobuf responses emitted by the method.
     * @since 5.3.0
     */
    public List<Message> invokeProtobufMethod(String serviceName, String methodName, Message requestMessage) {
        return invoke(serviceName, resolveProtobufMethod(serviceName, methodName).executableMethod(), requestMessage);
    }

    private List<Message> invoke(String serviceName, ExecutableMethod<?, ?> grpcMethod, Message requestMessage) {
        Object beanInstance = resolveBeanInstance(serviceName, grpcMethod);
        final List<Message> responseMessages;
        try {
            responseMessages = invokeGrpcMethodReflectively(beanInstance, (ExecutableMethod<Object, Object>) grpcMethod, requestMessage);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GrpcInvocationException("gRPC method invocation was interrupted: " + e.getMessage(), e);
        }
        return responseMessages;
    }

    /**
     * Parses a protobuf request payload for a gRPC method, identified by its protobuf names.
     *
     * @param serviceName The fully qualified protobuf service name, for example {@code helloworld.Greeter}.
     * @param methodName The protobuf method name, for example {@code SayHello}.
     * @param requestBytes The protobuf request bytes.
     * @return The decoded request message.
     * @since 5.3.0
     */
    public Message parseRequestMessage(String serviceName, String methodName, byte[] requestBytes) {
        MethodDescriptor<?, ?> methodDescriptor = Objects.requireNonNull(resolveProtobufMethod(serviceName, methodName).methodDescriptor());
        try {
            return (Message) methodDescriptor.getRequestMarshaller()
                .parse(new ByteArrayInputStream(requestBytes));
        } catch (RuntimeException e) {
            var hse = new HttpStatusException(HttpStatus.BAD_REQUEST, "Failed to parse protobuf request: " + e.getMessage());
            hse.initCause(e);
            throw hse;
        }
    }

    private String toJson(List<Message> responseMessages) {
        if (responseMessages.isEmpty()) {
            return "[]";
        } else if (responseMessages.size() == 1) {
            return toJsonWithinLimit(responseMessages.get(0));
        } else {
            return toJsonArray(responseMessages);
        }
    }

    private ExecutableMethod<?, ?> resolveGrpcMethod(String serviceName, String methodName) {
        return registry.getExecutableMethod(serviceName, methodName)
            .orElseThrow(() -> methodNotFound(serviceName, methodName));
    }

    private GrpcServiceRegistry.RegisteredMethod resolveProtobufMethod(String serviceName, String methodName) {
        return registry.getRegisteredProtobufMethod(serviceName, methodName)
            .orElseThrow(() -> methodNotFound(serviceName, methodName));
    }

    private static MethodNotFoundException methodNotFound(String serviceName, String methodName) {
        LOG.warn("Method '{}' not found in service '{}'", methodName, serviceName);
        return new MethodNotFoundException(methodName);
    }

    private Object resolveBeanInstance(String serviceName, ExecutableMethod<?, ?> grpcMethod) {
        try {
            return context.getBean(grpcMethod.getDeclaringType());
        } catch (Exception e) {
            LOG.warn("Service '{}' not found via context for type {}", serviceName, grpcMethod.getDeclaringType().getName(), e);
            throw new ServiceNotFoundException(serviceName);
        }
    }

    @SuppressWarnings("unchecked")
    private Class<? extends Message> resolveRequestType(ExecutableMethod<?, ?> grpcMethod) {
        return (Class<? extends Message>) grpcMethod.getArguments()[0].getType();
    }

    /**
     * Invokes the gRPC method reflectively and collects all response messages.
     * Uses a StreamObserver to capture messages from unary or server-streaming calls.
     *
     * @param beanInstance The instance of the gRPC service bean.
     * @param method       The executable method representing the gRPC operation.
     * @param request      The Protobuf request message.
     * @return A List containing all Protobuf response messages received. Empty if none were received before completion/error.
     * @throws InterruptedException    If the waiting thread is interrupted.
     * @throws GrpcInvocationException If the call times out or an error occurs during execution.
     */
    private List<Message> invokeGrpcMethodReflectively(Object beanInstance,
                                                       ExecutableMethod<Object, Object> method,
                                                       Message request) throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        // Use a list to hold potentially multiple response messages
        // ArrayList is sufficient here as it's only modified by the gRPC thread
        // before the latch countdown, and read by the calling thread after await().
        final List<Message> responseHolder = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Throwable> errorHolder = new AtomicReference<>();
        final long[] responseBytes = new long[1];

        // Assuming the method signature is (RequestType, StreamObserver<ResponseType>)
        // The second argument should be the StreamObserver
        method.invoke(beanInstance, request, new StreamObserver<Message>() {

            @Override
            public void onNext(Message message) {
                synchronized (responseHolder) {
                    if (responseHolder.size() >= maxResponseMessages) {
                        fail(responseHolder, errorHolder, latch, "gRPC response exceeded the maximum response message count.");
                    }
                    int messageBytes = message.getSerializedSize();
                    if (responseBytes[0] > maxResponseBytes - messageBytes) {
                        fail(responseHolder, errorHolder, latch, "gRPC response exceeded the maximum response size.");
                    }
                    responseHolder.add(message);
                    responseBytes[0] += messageBytes;
                }
            }

            @Override
            public void onError(Throwable t) {
                LOG.error("gRPC method invocation resulted in error for method {} on bean {}", method.getName(), beanInstance.getClass().getSimpleName(), t);
                errorHolder.compareAndSet(null, t);
                latch.countDown(); // Signal completion (with error)
            }

            @Override
            public void onCompleted() {
                LOG.debug("gRPC method invocation completed successfully for method {} on bean {}", method.getName(), beanInstance.getClass().getSimpleName());
                latch.countDown(); // Signal normal completion
            }
        });

        // Wait for the gRPC call to complete (or timeout)
        if (!latch.await(GRPC_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            LOG.warn("Timeout waiting for gRPC method {} on bean {}", method.getName(), beanInstance.getClass().getSimpleName());
            // Clean up potentially held resources if the observer holds references? (Depends on impl)
            // Consider cancelling the call if possible, though tricky with reflection here.
            throw new GrpcInvocationException("Timeout (" + GRPC_CALL_TIMEOUT_SECONDS + "s) waiting for gRPC method response.");
        }

        // Check if an error occurred during the gRPC call
        if (errorHolder.get() != null) {
            throw new GrpcInvocationException("Error executing gRPC method: " + errorHolder.get().getMessage(), errorHolder.get());
        }

        // Return the list of collected messages
        return responseHolder;
    }

    private void fail(List<Message> responseHolder,
                      AtomicReference<Throwable> errorHolder,
                      CountDownLatch latch,
                      String message) {
        GrpcInvocationException exception = new GrpcInvocationException(message);
        errorHolder.compareAndSet(null, exception);
        responseHolder.clear();
        latch.countDown();
        throw exception;
    }

    private String toJsonWithinLimit(Message responseMessage) {
        String responseJson = transcoder.toJson(responseMessage);
        if (responseJson.getBytes(StandardCharsets.UTF_8).length > maxResponseBytes) {
            throw new GrpcInvocationException("gRPC response exceeded the maximum JSON response size.");
        }
        return responseJson;
    }

    private String toJsonArray(List<Message> responseMessages) {
        StringBuilder jsonResponse = new StringBuilder("[");
        long responseBytes = 1;
        for (Message responseMessage : responseMessages) {
            String responseJson = transcoder.toJson(responseMessage);
            long additionalBytes = responseJson.getBytes(StandardCharsets.UTF_8).length;
            if (jsonResponse.length() > 1) {
                additionalBytes++;
            }
            if (responseBytes + additionalBytes + 1 > maxResponseBytes) {
                throw new GrpcInvocationException("gRPC response exceeded the maximum JSON response size.");
            }
            if (jsonResponse.length() > 1) {
                jsonResponse.append(',');
            }
            jsonResponse.append(responseJson);
            responseBytes += additionalBytes;
        }
        jsonResponse.append(']');
        return jsonResponse.toString();
    }
}
