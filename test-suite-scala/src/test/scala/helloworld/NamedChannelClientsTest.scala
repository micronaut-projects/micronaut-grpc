package helloworld

import io.grpc.stub.StreamObserver
import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import scala.compiletime.uninitialized

@Property(name = "spec.name", value = "NamedChannelClientsTest")
@Property(name = "grpc.server.port", value = "50152")
@Property(name = "grpc.channels.greeter.address", value = "localhost:50152")
@Property(name = "grpc.channels.greeter.plaintext", value = "true")
@MicronautTest
class NamedChannelClientsTest:

  @Inject
  var greeterStub: GreeterGrpc.GreeterStub = uninitialized

  @Test
  def testNamedChannel(): Unit =
    val message = CompletableFuture[String]()
    greeterStub.sayHello(HelloRequest.newBuilder().setName("Fred").build(), new StreamObserver[HelloReply]:
      override def onNext(reply: HelloReply): Unit = message.complete(reply.getMessage)
      override def onError(t: Throwable): Unit = message.completeExceptionally(t)
      // the reply is already published by onNext; nothing to do on completion
      override def onCompleted(): Unit = ()
    )
    assertEquals("Hello Fred", message.get(10, TimeUnit.SECONDS))
