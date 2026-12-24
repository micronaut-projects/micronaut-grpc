// tag::imports[]
import { ServerInterceptor } from "java:io.grpc";
import { Bean, Factory } from "java:io.micronaut.context.annotation";
import { OrderedServerInterceptor } from "java:io.micronaut.grpc.server.interceptor";
import { Singleton } from "java:jakarta.inject";
import { CustomInterceptor } from "./CustomInterceptor";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "ServerInterceptorTest" })
// tag::clazz[]
@Factory // <1>
export class ServerInterceptorFactory {

    @Bean // <2>
    @Singleton
    customServerInterceptor(): ServerInterceptor {
        return new OrderedServerInterceptor(new CustomInterceptor(), 10); // <3>
    }
}
// end::clazz[]
