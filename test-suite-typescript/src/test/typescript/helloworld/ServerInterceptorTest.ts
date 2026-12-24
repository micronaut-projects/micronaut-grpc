import { GreeterGrpc, HelloRequest, InterceptedCalls } from "java:helloworld";
import { Property } from "java:io.micronaut.context.annotation";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "ServerInterceptorTest" })
@MicronautTest
@ExecuteOn(TaskExecutors.BLOCKING)
export class ServerInterceptorTest {

    @Inject
    private blockingStub!: GreeterGrpc.GreeterBlockingStub;

    @Test
    testInterceptorsAreRegistered(): void {
        InterceptedCalls.clear();
        const request = HelloRequest.newBuilder().setName("Fred").build();
        Assertions.assertEquals("Hello Fred", this.blockingStub.sayHello(request).getMessage());

        // the ordered bean and the interceptor wrapped by the factory both intercept the call
        Assertions.assertEquals("helloworld.Greeter/SayHello,helloworld.Greeter/SayHello", InterceptedCalls.names());
    }
}
