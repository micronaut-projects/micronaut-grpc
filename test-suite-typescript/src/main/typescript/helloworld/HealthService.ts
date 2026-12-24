// tag::imports[]
import { HealthCheckResponse } from "java:io.grpc.health.v1";
import { HealthStatusManager } from "java:io.grpc.protobuf.services";
import { Singleton } from "java:jakarta.inject";
// end::imports[]

// tag::clazz[]
@Singleton
export class HealthService {

    constructor(private readonly healthStatusManager: HealthStatusManager | null) {
    }

    setStatus(serviceName: string, status: HealthCheckResponse.ServingStatus): void {
        this.healthStatusManager?.setStatus(serviceName, status);
    }
}
// end::clazz[]
