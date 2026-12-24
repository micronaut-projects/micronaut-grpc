// tag::imports[]
import { ManagedChannelBuilder } from "java:io.grpc";
import { BeanCreatedEvent, BeanCreatedEventListener } from "java:io.micronaut.context.event";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "ManagedChannelBuilderListenerTest" })
// tag::clazz[]
@Singleton
export class ManagedChannelBuilderListener implements BeanCreatedEventListener<ManagedChannelBuilder<any>> {

    onCreated(event: BeanCreatedEvent<ManagedChannelBuilder<any>>): ManagedChannelBuilder<any> {
        const channelBuilder = event.getBean();
        channelBuilder.maxInboundMessageSize(1024);
        return channelBuilder;
    }
}
// end::clazz[]
