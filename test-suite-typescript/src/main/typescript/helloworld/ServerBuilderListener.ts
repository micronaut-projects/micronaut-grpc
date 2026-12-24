// tag::imports[]
import { ServerBuilder } from "java:io.grpc";
import { BeanCreatedEvent, BeanCreatedEventListener } from "java:io.micronaut.context.event";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "ServerBuilderListenerTest" })
// tag::clazz[]
@Singleton
export class ServerBuilderListener implements BeanCreatedEventListener<ServerBuilder<any>> {

    onCreated(event: BeanCreatedEvent<ServerBuilder<any>>): ServerBuilder<any> {
        const builder = event.getBean();
        builder.maxInboundMessageSize(1024);
        return builder;
    }
}
// end::clazz[]
