import { HelloRequest, ReactorReactiveGreeterGrpc } from "java:helloworld";
import { ManagedChannel } from "java:io.grpc";
import { Bean, Factory } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { GrpcServerChannel } from "java:io.micronaut.grpc.server";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

// tag::reactive-test[]
@MicronautTest
export class ReactiveGreetingEndpointTest {

    @Inject
    private reactiveStub!: ReactorReactiveGreeterGrpc.ReactorReactiveGreeterStub;

    @Test
    async testReactiveHelloWorld(): Promise<void> {
        const request = HelloRequest.newBuilder().setName("Fred").build();
        const reply = await this.reactiveStub.sayHello(request);

        Assertions.assertEquals("Hello Fred", reply?.getMessage());
    }
}
// end::reactive-test[]

@Factory
export class ReactiveClients {
    // tag::reactive-client[]
    @Bean
    reactiveStub(
        @GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel): ReactorReactiveGreeterGrpc.ReactorReactiveGreeterStub {
        return ReactorReactiveGreeterGrpc.newReactorStub(channel);
    }
    // end::reactive-client[]
}
