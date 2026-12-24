// tag::imports[]
import { StreamObserver } from "java:io.grpc.stub";
import { GrpcRestJsonExposed } from "java:io.micronaut.grpc.annotation";
import { Singleton } from "java:jakarta.inject";
import { GreeterGrpc, HelloRequest, HelloResponse } from "java:org.example.grpc";
import { Logger } from "micronaut";
// end::imports[]

// tag::clazz[]
const LOG = new Logger("helloworld.GreeterService");

@Singleton
export class GreeterService extends GreeterGrpc.GreeterImplBase {

    @GrpcRestJsonExposed
    sayHello(request: HelloRequest, responseObserver: StreamObserver<HelloResponse>): void {
        LOG.debug(() => `Received request: ${request}`);
        const name = request.getName();
        const greeting = "Hello, " + name;

        const reply = HelloResponse.newBuilder()
            .setGreeting(greeting)
            .build();

        responseObserver.onNext(reply);
        responseObserver.onCompleted();
    }
}
// end::clazz[]
