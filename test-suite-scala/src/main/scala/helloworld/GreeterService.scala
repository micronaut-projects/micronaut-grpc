package helloworld

// tag::imports[]
import io.grpc.stub.StreamObserver
import io.micronaut.grpc.annotation.GrpcRestJsonExposed
import jakarta.inject.Singleton
import org.example.grpc.GreeterGrpc
import org.example.grpc.HelloRequest
import org.example.grpc.HelloResponse
import org.slf4j.LoggerFactory
// end::imports[]

// tag::clazz[]
@Singleton
class GreeterService extends GreeterGrpc.GreeterImplBase:

  import GreeterService.LOG

  @GrpcRestJsonExposed
  override def sayHello(request: HelloRequest, responseObserver: StreamObserver[HelloResponse]): Unit =
    LOG.debug("Received request: {}", request)
    val reply = HelloResponse.newBuilder()
      .setGreeting(s"Hello, ${request.getName}")
      .build()
    responseObserver.onNext(reply)
    responseObserver.onCompleted()

object GreeterService:
  private val LOG = LoggerFactory.getLogger(classOf[GreeterService])
// end::clazz[]
