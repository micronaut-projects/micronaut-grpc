package helloworld

import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

@Property(name = "spec.name", value = "DnsClientsTest")
@MicronautTest
class DnsClientsTest:

  @Inject
  var greeterStub: GreeterGrpc.GreeterStub = uninitialized

  @Test
  def testDnsTarget(): Unit =
    assertEquals("greeter", greeterStub.getChannel.authority())
