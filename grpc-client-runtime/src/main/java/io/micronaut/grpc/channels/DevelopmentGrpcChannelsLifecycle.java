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

import io.micronaut.context.BeanContext;
import io.micronaut.context.BeanRegistration;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.env.DevelopmentActive;
import io.micronaut.core.annotation.Internal;
import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Tells the channels kept from the previous generation, in development mode, that a generation without a channel ends.
 * The factory of the channels tells them otherwise, once the beans that call on them are destroyed, but it is only
 * created by a generation that injects a channel: without this bean, the channels kept for a generation that injects
 * none would stay open, with their connections, until the development runtime closes.
 *
 * <p>The kept channels are looked up among the beans the context adopted, rather than injected, so that an application
 * that uses no channel does not create them.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
@Context
@DevelopmentActive
final class DevelopmentGrpcChannelsLifecycle {

    /**
     * The channels kept from the previous generation, if any.
     */
    private final @Nullable DevelopmentGrpcChannels adopted;
    /**
     * Whether the generation created the factory of the channels, which then tells them that it ends.
     */
    private volatile boolean factoryCreated;

    /**
     * @param beanContext The context of the generation
     */
    DevelopmentGrpcChannelsLifecycle(BeanContext beanContext) {
        adopted = beanContext.getActiveBeanRegistrations(DevelopmentGrpcChannels.class).stream()
            .map(BeanRegistration::getBean)
            .findFirst()
            .orElse(null);
    }

    /**
     * Called as the factory of the channels of the generation is created.
     */
    void factoryCreated() {
        factoryCreated = true;
    }

    @PreDestroy
    void generationEnded() {
        if (adopted != null && !factoryCreated) {
            adopted.generationEnded(List.of());
        }
    }
}
