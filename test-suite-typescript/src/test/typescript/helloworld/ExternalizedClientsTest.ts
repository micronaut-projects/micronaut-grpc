import { GreeterGrpc } from "java:helloworld";
import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "ExternalizedClientsTest" })
@Property({ name: "my.server", value: "localhost" })
@Property({ name: "my.port", value: "8443" })
@MicronautTest
export class ExternalizedClientsTest {

    @Inject
    private greeterStub!: GreeterGrpc.GreeterStub;

    @Test
    testChannelTargetIsResolvedFromConfiguration(): void {
        Assertions.assertEquals("localhost:8443", this.greeterStub.getChannel().authority());
    }
}
