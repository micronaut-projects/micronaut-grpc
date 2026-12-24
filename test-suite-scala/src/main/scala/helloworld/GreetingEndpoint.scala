package helloworld

// tag::imports[]
import io.grpc.stub.StreamObserver

import jakarta.inject.Singleton
// end::imports[]

// tag::clazz[]
@Singleton
class GreetingEndpoint(greetingService: GreetingService) // <2>
    extends GreeterGrpc.GreeterImplBase: // <1>

  override def sayHello(request: HelloRequest, responseObserver: StreamObserver[HelloReply]): Unit =
    // <3>
    val message = greetingService.sayHello(request.getName)
    val reply = HelloReply.newBuilder().setMessage(message).build()
    responseObserver.onNext(reply)
    responseObserver.onCompleted()
// end::clazz[]
