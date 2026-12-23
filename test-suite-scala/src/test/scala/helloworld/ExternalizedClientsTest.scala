package helloworld

import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

@Property(name = "spec.name", value = "ExternalizedClientsTest")
@Property(name = "my.server", value = "localhost")
@Property(name = "my.port", value = "8443")
@MicronautTest
class ExternalizedClientsTest:

  @Inject
  var greeterStub: GreeterGrpc.GreeterStub = uninitialized

  @Test
  def testChannelTargetIsResolvedFromConfiguration(): Unit =
    assertEquals("localhost:8443", greeterStub.getChannel.authority())
