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
import io.grpc.CallOptions;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.micronaut.core.annotation.Internal;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.exceptions.HttpStatusException;
import io.micronaut.protobuf.json.GrpcJsonConfiguration;
import io.micronaut.protobuf.json.exception.MethodNotFoundException;
import io.micronaut.protobuf.json.registry.GrpcServiceRegistry;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Calls the exposed gRPC methods for gRPC-Web requests, through the server interceptors of the application. Methods are
 * identified by their protobuf names, for example {@code helloworld.Greeter} and {@code SayHello}.
 *
 * @since 5.3.0
 */
@Internal
@Singleton
public class GrpcWebInvoker {

    private static final long TIMEOUT_SECONDS = 10;

    private final GrpcServiceRegistry registry;
    private final InProcessGrpcServer server;
    private final GrpcJsonConfiguration configuration;

    GrpcWebInvoker(GrpcServiceRegistry registry, InProcessGrpcServer server, GrpcJsonConfiguration configuration) {
        this.registry = registry;
        this.server = server;
        this.configuration = configuration;
    }

    /**
     * Parses a protobuf request.
     *
     * @param serviceName The fully qualified protobuf service name
     * @param methodName The protobuf method name
     * @param requestBytes The protobuf request bytes
     * @return The request message
     */
    public Message parseRequest(String serviceName, String methodName, byte[] requestBytes) {
        MethodDescriptor<Message, Message> method = resolve(serviceName, methodName);
        try {
            return method.getRequestMarshaller().parse(new ByteArrayInputStream(requestBytes));
        } catch (RuntimeException e) {
            var hse = new HttpStatusException(HttpStatus.BAD_REQUEST, "Failed to parse protobuf request: " + e.getMessage());
            hse.initCause(e);
            throw hse;
        }
    }

    /**
     * Calls a unary or server streaming method and collects its responses. Does not block, because the service runs on
     * the same executor as the callers: callers that wait could take every thread of a bounded executor.
     *
     * @param serviceName The fully qualified protobuf service name
     * @param methodName The protobuf method name
     * @param request The request message
     * @param headers The headers of the HTTP request, sent as gRPC metadata
     * @return The response messages, or a {@link io.grpc.StatusRuntimeException} if the call fails or its responses
     * exceed the configured limits
     */
    public CompletableFuture<List<Message>> invoke(String serviceName, String methodName, Message request, HttpHeaders headers) {
        MethodDescriptor<Message, Message> method = resolve(serviceName, methodName);
        if (!method.getType().clientSendsOneMessage()) {
            return CompletableFuture.failedFuture(Status.UNIMPLEMENTED.withDescription("Client streaming is not supported").asRuntimeException());
        }
        CallOptions options = CallOptions.DEFAULT.withDeadlineAfter(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        ResponseCollector collector = new ResponseCollector(configuration.getMaxResponseMessages(), configuration.getMaxResponseBytes());
        ClientCalls.asyncServerStreamingCall(server.channel(headers).newCall(method, options), request, collector);
        return collector.result;
    }

    @SuppressWarnings("unchecked")
    private MethodDescriptor<Message, Message> resolve(String serviceName, String methodName) {
        return (MethodDescriptor<Message, Message>) registry.getRegisteredProtobufMethod(serviceName, methodName)
            .map(method -> Objects.requireNonNull(method.methodDescriptor()))
            .orElseThrow(() -> new MethodNotFoundException(methodName));
    }

    /**
     * Collects the responses of a call, and cancels the call when they exceed a limit.
     */
    private static final class ResponseCollector implements ClientResponseObserver<Message, Message> {

        private final CompletableFuture<List<Message>> result = new CompletableFuture<>();
        private final List<Message> messages = new ArrayList<>();
        private final int maxMessages;
        private long remainingBytes;
        private @Nullable ClientCallStreamObserver<Message> call;

        ResponseCollector(int maxMessages, long maxBytes) {
            this.maxMessages = maxMessages;
            this.remainingBytes = maxBytes;
        }

        @Override
        public void beforeStart(ClientCallStreamObserver<Message> requestStream) {
            call = requestStream;
        }

        @Override
        public void onNext(Message message) {
            if (result.isDone()) {
                return;
            }
            remainingBytes -= message.getSerializedSize();
            if (messages.size() >= maxMessages) {
                exceeded("gRPC response exceeded the maximum response message count");
            } else if (remainingBytes < 0) {
                exceeded("gRPC response exceeded the maximum response size");
            } else {
                messages.add(message);
            }
        }

        @Override
        public void onError(Throwable t) {
            result.completeExceptionally(t);
        }

        @Override
        public void onCompleted() {
            result.complete(messages);
        }

        private void exceeded(String description) {
            messages.clear();
            result.completeExceptionally(Status.RESOURCE_EXHAUSTED.withDescription(description).asRuntimeException());
            if (call != null) {
                call.cancel(description, null);
            }
        }
    }
}
