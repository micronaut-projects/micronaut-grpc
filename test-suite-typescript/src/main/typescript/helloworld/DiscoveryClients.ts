// tag::imports[]
import { GreeterGrpc } from "java:helloworld";
import { ManagedChannel } from "java:io.grpc";
import { Bean, Factory } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "DiscoveryClientsTest" })
// tag::clazz[]
@Factory
export class DiscoveryClients {

    @Singleton
    @Bean
    greeterStub(
        @GrpcChannel("greeter")
        channel: ManagedChannel): GreeterGrpc.GreeterStub {
        return GreeterGrpc.newStub(
            channel
        );
    }
}
// end::clazz[]
