package helloworld

import io.grpc.ManagedChannel
import io.grpc.health.v1.HealthCheckRequest
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.health.v1.HealthGrpc
import io.grpc.protobuf.services.HealthStatusManager
import io.micronaut.context.annotation.Bean
import io.micronaut.context.annotation.Factory
import io.micronaut.grpc.annotation.GrpcChannel
import io.micronaut.grpc.server.GrpcServerChannel
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

@MicronautTest
class HealthCheckTest:

  @Inject
  var healthStub: HealthGrpc.HealthBlockingStub = uninitialized

  @Inject
  var healthService: HealthService = uninitialized

  @Test
  def testHealth(): Unit =
    assertEquals(ServingStatus.SERVING, status)

    healthService.setStatus(HealthStatusManager.SERVICE_NAME_ALL_SERVICES, ServingStatus.NOT_SERVING)

    assertEquals(ServingStatus.NOT_SERVING, status)

  private def status: ServingStatus =
    healthStub.check(HealthCheckRequest.newBuilder().build()).getStatus

object HealthCheckTest:

  @Factory
  class HealthClients:

    @Bean
    def blockingStub(@GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel): HealthGrpc.HealthBlockingStub =
      HealthGrpc.newBlockingStub(channel)
