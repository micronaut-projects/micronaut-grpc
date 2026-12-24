import { HelloReply, HelloRequest, ReactorReactiveGreeterGrpc } from "java:helloworld";
import { Singleton } from "java:jakarta.inject";
import { Mono } from "java:reactor.core.publisher";
import type { JavaSinglePublisher } from "micronaut";
import { GreetingService } from "./GreetingService";

// tag::reactive-service[]
@Singleton
export class ReactiveGreetingEndpoint extends ReactorReactiveGreeterGrpc.ReactiveGreeterImplBase {

    constructor(private readonly greetingService: GreetingService) {
        super();
    }

    sayHello(request: HelloRequest | JavaSinglePublisher<HelloRequest>): JavaSinglePublisher<HelloReply> {
        return Mono.fromCompletionStage(async () => {
            const helloRequest = await request;
            return HelloReply.newBuilder()
                .setMessage(this.greetingService.sayHello(helloRequest!.getName()))
                .build();
        });
    }
}
// end::reactive-service[]
