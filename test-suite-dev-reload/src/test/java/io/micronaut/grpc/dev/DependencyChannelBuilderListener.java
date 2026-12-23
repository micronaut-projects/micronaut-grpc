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

import io.grpc.netty.NettyChannelBuilder;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.BeanCreatedEvent;
import io.micronaut.context.event.BeanCreatedEventListener;
import jakarta.inject.Singleton;

/**
 * A listener of the channel builder that is not a class of the application, as one of a dependency is: it is loaded by
 * the classloader the development runtime keeps across restarts.
 */
@Singleton
@Requires(property = DependencyChannelBuilderListener.ENABLED, value = "true")
public class DependencyChannelBuilderListener implements BeanCreatedEventListener<NettyChannelBuilder> {

    static final String ENABLED = "test.dependency-listener.channel";

    @Override
    public NettyChannelBuilder onCreated(BeanCreatedEvent<NettyChannelBuilder> event) {
        return event.getBean();
    }
}
