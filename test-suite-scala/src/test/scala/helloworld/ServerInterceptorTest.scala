package helloworld

import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

@Property(name = "spec.name", value = "ServerInterceptorTest")
@MicronautTest
class ServerInterceptorTest:

  @Inject
  var blockingStub: GreeterGrpc.GreeterBlockingStub = uninitialized

  @Test
  def testInterceptorsAreRegistered(): Unit =
    val request = HelloRequest.newBuilder().setName("Fred").build()
    assertEquals("Hello Fred", blockingStub.sayHello(request).getMessage)
    // the ordered bean and the interceptor wrapped by the factory both intercept the call
    assertEquals(
      List("helloworld.Greeter/SayHello", "helloworld.Greeter/SayHello"),
      CustomInterceptor.Intercepted.asScala.toList
    )
