import { HttpRequest, MediaType } from "java:io.micronaut.http";
import { HttpClient } from "java:io.micronaut.http.client";
import { Client } from "java:io.micronaut.http.client.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@MicronautTest
export class GreeterServiceTest {

    @Inject
    @Client("/")
    private client!: HttpClient;

    @Test
    async testJsonOverHttp(): Promise<void> {
        const response = await this.client.retrieve(
            HttpRequest.POST("/grpc-json/GreeterService/sayHello", '{"name": "YourName"}')
                .contentType(MediaType.APPLICATION_JSON)
        );
        Assertions.assertEquals("Hello, YourName", JSON.parse(`${response}`).greeting);
    }
}
