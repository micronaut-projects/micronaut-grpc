// tag::imports[]
import { Metadata, ServerCall, ServerCallHandler, ServerInterceptor } from "java:io.grpc";
import { Ordered } from "java:io.micronaut.core.order";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { InterceptedCalls } from "java:helloworld";
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "ServerInterceptorTest" })
// tag::clazz[]
@Singleton // <1>
export class CustomInterceptor implements ServerInterceptor, Ordered { // <2>

    interceptCall<T, R>(call: ServerCall<T, R>,
                        headers: Metadata,
                        next: ServerCallHandler<T, R>): ServerCall.Listener<T> {
        // end::clazz[]
        InterceptedCalls.add(call.getMethodDescriptor().getFullMethodName());
        // tag::clazz[]
        return next.startCall(call, headers);
    }

    getOrder(): number {
        return 10; // <3>
    }
}
// end::clazz[]
