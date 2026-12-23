package helloworld

// tag::imports[]
import io.grpc.ManagedChannel
import io.micronaut.context.annotation.Bean
import io.micronaut.context.annotation.Factory
import io.micronaut.grpc.annotation.GrpcChannel
import io.micronaut.grpc.server.GrpcServerChannel
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized
// end::imports[]

// tag::test[]
@MicronautTest // <1>
class GreetingEndpointTest:

  @Inject
  var blockingStub: GreeterGrpc.GreeterBlockingStub = uninitialized // <2>

  @Test
  def testHelloWorld(): Unit =
    val request = HelloRequest.newBuilder() // <3>
      .setName("Fred")
      .build()
    assertEquals("Hello Fred", blockingStub.sayHello(request).getMessage)
// end::test[]

// tag::clients[]
@Factory
class Clients:

  @Bean
  def blockingStub(
    @GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel // <1>
  ): GreeterGrpc.GreeterBlockingStub =
    GreeterGrpc.newBlockingStub(channel) // <2>
// end::clients[]
