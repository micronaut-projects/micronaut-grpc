import { GreeterGrpc, HelloRequest } from "java:helloworld";
import { ManagedChannel, Status, StatusRuntimeException } from "java:io.grpc";
import { Bean, Factory, Property, Requires } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject, Named } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "ManagedChannelBuilderListenerTest" })
@Property({ name: "grpc.server.port", value: "50201" })
@Property({ name: "grpc.channels.greeter.address", value: "localhost:50201" })
@Property({ name: "grpc.channels.greeter.plaintext", value: "true" })
@MicronautTest
@ExecuteOn(TaskExecutors.BLOCKING)
export class ManagedChannelBuilderListenerTest {

    @Inject
    @Named("greeter")
    private greeterStub!: GreeterGrpc.GreeterBlockingStub;

    @Test
    testMaxInboundMessageSize(): void {
        // the reply is larger than the 1024 bytes the channel accepts
        const request = HelloRequest.newBuilder().setName("x".repeat(2000)).build();
        const ex = Assertions.assertThrows(StatusRuntimeException, () => this.greeterStub.sayHello(request));
        Assertions.assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode());
    }
}

// the "grpc-server" test channel bypasses the channel builders, so the test uses the named "greeter" channel
@Requires({ property: "spec.name", value: "ManagedChannelBuilderListenerTest" })
@Factory
export class GreeterChannelClients {

    @Bean
    @Named("greeter")
    greeterStub(@GrpcChannel("greeter") channel: ManagedChannel): GreeterGrpc.GreeterBlockingStub {
        return GreeterGrpc.newBlockingStub(channel);
    }
}
