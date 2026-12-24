// tag::imports[]
import { GreeterGrpc, HelloRequest } from "java:helloworld";
import { ManagedChannel } from "java:io.grpc";
import { Bean, Factory } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { GrpcServerChannel } from "java:io.micronaut.grpc.server";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";
// end::imports[]

// tag::test[]
@MicronautTest // <1>
@ExecuteOn(TaskExecutors.BLOCKING)
export class GreetingEndpointTest {

    @Inject
    private blockingStub!: GreeterGrpc.GreeterBlockingStub; // <2>

    @Test
    testHelloWorld(): void {
        const request = HelloRequest.newBuilder() // <3>
            .setName("Fred")
            .build();

        Assertions.assertEquals(
            "Hello Fred",
            this.blockingStub.sayHello(request)
                .getMessage()
        );
    }
}
// end::test[]

// tag::clients[]
@Factory
export class Clients {

    @Bean
    blockingStub(
        @GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel): GreeterGrpc.GreeterBlockingStub { // <1>
        return GreeterGrpc.newBlockingStub( // <2>
            channel
        );
    }
}
// end::clients[]
