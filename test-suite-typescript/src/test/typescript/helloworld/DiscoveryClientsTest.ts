import { GreeterGrpc } from "java:helloworld";
import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "DiscoveryClientsTest" })
@Property({ name: "grpc.client.discovery.enabled", value: "true" })
@MicronautTest
export class DiscoveryClientsTest {

    @Inject
    private greeterStub!: GreeterGrpc.GreeterStub;

    @Test
    testServiceIdTarget(): void {
        Assertions.assertEquals("//greeter", this.greeterStub.getChannel().authority());
    }
}
