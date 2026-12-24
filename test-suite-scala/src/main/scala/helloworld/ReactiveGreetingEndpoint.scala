package helloworld

import jakarta.inject.Singleton
import reactor.core.publisher.Mono

// tag::reactive-service[]
@Singleton
class ReactiveGreetingEndpoint(greetingService: GreetingService)
    extends ReactorReactiveGreeterGrpc.ReactiveGreeterImplBase:

  override def sayHello(request: Mono[HelloRequest]): Mono[HelloReply] =
    request.map: helloRequest =>
      HelloReply.newBuilder()
        .setMessage(greetingService.sayHello(helloRequest.getName))
        .build()
// end::reactive-service[]
