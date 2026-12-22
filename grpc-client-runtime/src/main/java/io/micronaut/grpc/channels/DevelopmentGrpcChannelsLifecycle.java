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

/**
 * Tells the channels kept from the previous generation, in development mode, that a generation starts and ends. The
 * factory of the channels is only created by a generation that injects one: without this bean, the channels kept for a
 * generation that injects none would stay open, with their connections, until the development runtime closes.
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
     * The channels kept from the previous generation, if any. Those the first generation creates are told by the
     * factory that asks for them.
     */
    private final @Nullable DevelopmentGrpcChannels adopted;

    /**
     * @param beanContext The context of the generation
     */
    DevelopmentGrpcChannelsLifecycle(BeanContext beanContext) {
        adopted = beanContext.getActiveBeanRegistrations(DevelopmentGrpcChannels.class).stream()
            .map(BeanRegistration::getBean)
            .findFirst()
            .orElse(null);
        if (adopted != null) {
            adopted.generationStarted();
        }
    }

    @PreDestroy
    void generationEnded() {
        if (adopted != null) {
            adopted.generationEnded();
        }
    }
}
