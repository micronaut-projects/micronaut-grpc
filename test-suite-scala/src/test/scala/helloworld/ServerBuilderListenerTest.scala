package helloworld

import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

@Property(name = "spec.name", value = "ServerBuilderListenerTest")
@MicronautTest
class ServerBuilderListenerTest:

  @Inject
  var blockingStub: GreeterGrpc.GreeterBlockingStub = uninitialized

  @Test
  def testMaxInboundMessageSize(): Unit =
    val request = HelloRequest.newBuilder()
      .setName("x" * 2000)
      .build()
    val ex = assertThrows(classOf[StatusRuntimeException], () => blockingStub.sayHello(request))
    assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus.getCode)
