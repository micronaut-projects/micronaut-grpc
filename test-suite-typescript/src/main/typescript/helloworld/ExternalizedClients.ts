// tag::imports[]
import { GreeterGrpc } from "java:helloworld";
import { ManagedChannel } from "java:io.grpc";
import { Factory } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "ExternalizedClientsTest" })
// tag::clazz[]
@Factory
export class ExternalizedClients {

    @Singleton
    greeterStub(
        @GrpcChannel("https://${my.server}:${my.port}")
        channel: ManagedChannel): GreeterGrpc.GreeterStub {
        return GreeterGrpc.newStub(
            channel
        );
    }
}
// end::clazz[]
