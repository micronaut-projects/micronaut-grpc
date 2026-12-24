package helloworld

import io.grpc.ManagedChannel
import io.micronaut.context.annotation.Bean
import io.micronaut.context.annotation.Factory
import io.micronaut.grpc.annotation.GrpcChannel
import io.micronaut.grpc.server.GrpcServerChannel
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Mono

import java.time.Duration
import scala.compiletime.uninitialized

// tag::reactive-test[]
@MicronautTest
class ReactiveGreetingEndpointTest:

  @Inject
  var reactiveStub: ReactorReactiveGreeterGrpc.ReactorReactiveGreeterStub = uninitialized

  @Test
  def testReactiveHelloWorld(): Unit =
    val message = Mono.just(HelloRequest.newBuilder().setName("Fred").build())
      .transform(request => reactiveStub.sayHello(request))
      .map(_.getMessage)
      .block(Duration.ofSeconds(5))

    assertEquals("Hello Fred", message)
// end::reactive-test[]

@Factory
class ReactiveClients:

  // tag::reactive-client[]
  @Bean
  def reactiveStub(
    @GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel
  ): ReactorReactiveGreeterGrpc.ReactorReactiveGreeterStub =
    ReactorReactiveGreeterGrpc.newReactorStub(channel)
  // end::reactive-client[]
