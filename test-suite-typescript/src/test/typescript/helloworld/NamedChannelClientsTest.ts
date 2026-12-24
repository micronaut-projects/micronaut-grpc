import { GreeterGrpc, HelloReply, HelloRequest } from "java:helloworld";
import { StreamObserver } from "java:io.grpc.stub";
import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Throwable } from "java:java.lang";
import { Assertions, Test } from "java:org.junit.jupiter.api";

export class ReplyObserver implements StreamObserver<HelloReply> {

    constructor(private readonly resolve: (message: string) => void,
                private readonly reject: (error: Throwable) => void) {
    }

    onNext(reply: HelloReply): void {
        this.resolve(reply.getMessage());
    }

    onError(error: Throwable): void {
        this.reject(error);
    }

    onCompleted(): void {
        // onNext has passed the reply on
    }
}

@Property({ name: "spec.name", value: "NamedChannelClientsTest" })
@Property({ name: "grpc.server.port", value: "50202" })
@Property({ name: "grpc.channels.greeter.address", value: "localhost:50202" })
@Property({ name: "grpc.channels.greeter.plaintext", value: "true" })
@MicronautTest
export class NamedChannelClientsTest {

    @Inject
    private greeterStub!: GreeterGrpc.GreeterStub;

    @Test
    async testNamedChannel(): Promise<void> {
        const request = HelloRequest.newBuilder().setName("Fred").build();
        const message = await new Promise<string>((resolve, reject) => {
            this.greeterStub.sayHello(request, new ReplyObserver(resolve, reject));
        });
        Assertions.assertEquals("Hello Fred", message);
    }
}
