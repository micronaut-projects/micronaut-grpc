// tag::imports[]
import { GreeterGrpc, HelloReply, HelloRequest } from "java:helloworld";
import { StreamObserver } from "java:io.grpc.stub";
import { Singleton } from "java:jakarta.inject";
import { GreetingService } from "./GreetingService";
// end::imports[]

// tag::clazz[]
@Singleton
export class GreetingEndpoint extends GreeterGrpc.GreeterImplBase { // <1>

    // <2>
    constructor(private readonly greetingService: GreetingService) {
        super();
    }

    sayHello(request: HelloRequest, responseObserver: StreamObserver<HelloReply>): void {
        // <3>
        const message = this.greetingService.sayHello(request.getName());
        const reply = HelloReply.newBuilder().setMessage(message).build();
        responseObserver.onNext(reply);
        responseObserver.onCompleted();
    }
}
// end::clazz[]
