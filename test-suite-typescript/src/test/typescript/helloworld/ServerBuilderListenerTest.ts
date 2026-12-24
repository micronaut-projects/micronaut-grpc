import { GreeterGrpc, HelloRequest } from "java:helloworld";
import { Status, StatusRuntimeException } from "java:io.grpc";
import { Property } from "java:io.micronaut.context.annotation";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "ServerBuilderListenerTest" })
@MicronautTest
@ExecuteOn(TaskExecutors.BLOCKING)
export class ServerBuilderListenerTest {

    @Inject
    private blockingStub!: GreeterGrpc.GreeterBlockingStub;

    @Test
    testMaxInboundMessageSize(): void {
        const request = HelloRequest.newBuilder().setName("x".repeat(2000)).build();
        const ex = Assertions.assertThrows(StatusRuntimeException, () => this.blockingStub.sayHello(request));
        Assertions.assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode());
    }
}
