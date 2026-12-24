import { ManagedChannel } from "java:io.grpc";
import { HealthCheckRequest, HealthCheckResponse, HealthGrpc } from "java:io.grpc.health.v1";
import { HealthStatusManager } from "java:io.grpc.protobuf.services";
import { Bean, Factory } from "java:io.micronaut.context.annotation";
import { GrpcChannel } from "java:io.micronaut.grpc.annotation";
import { GrpcServerChannel } from "java:io.micronaut.grpc.server";
import { TaskExecutors } from "java:io.micronaut.scheduling";
import { ExecuteOn } from "java:io.micronaut.scheduling.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";
import { HealthService } from "./HealthService";

@MicronautTest
@ExecuteOn(TaskExecutors.BLOCKING)
export class HealthCheckTest {

    @Inject
    private healthStub!: HealthGrpc.HealthBlockingStub;

    @Inject
    private healthService!: HealthService;

    @Test
    testHealth(): void {
        const request = HealthCheckRequest.newBuilder().build();
        Assertions.assertEquals(HealthCheckResponse.ServingStatus.SERVING, this.healthStub.check(request).getStatus());

        this.healthService.setStatus(HealthStatusManager.SERVICE_NAME_ALL_SERVICES, HealthCheckResponse.ServingStatus.NOT_SERVING);

        Assertions.assertEquals(HealthCheckResponse.ServingStatus.NOT_SERVING, this.healthStub.check(request).getStatus());
    }
}

@Factory
export class HealthClients {

    @Bean
    healthStub(@GrpcChannel(GrpcServerChannel.NAME) channel: ManagedChannel): HealthGrpc.HealthBlockingStub {
        return HealthGrpc.newBlockingStub(channel);
    }
}
