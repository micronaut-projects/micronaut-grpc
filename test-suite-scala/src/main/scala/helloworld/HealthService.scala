package helloworld

// tag::imports[]
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.protobuf.services.HealthStatusManager
import org.jspecify.annotations.Nullable

import jakarta.inject.Singleton
// end::imports[]

// tag::clazz[]
@Singleton
class HealthService(@Nullable healthStatusManager: HealthStatusManager | Null):

  def setStatus(serviceName: String, status: ServingStatus): Unit =
    if healthStatusManager != null then healthStatusManager.setStatus(serviceName, status)
// end::clazz[]
