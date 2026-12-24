package helloworld

// tag::imports[]
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.micronaut.core.order.Ordered
import jakarta.inject.Singleton
// end::imports[]
import io.micronaut.context.annotation.Requires

import java.util.concurrent.ConcurrentLinkedQueue

@Requires(property = "spec.name", value = "ServerInterceptorTest")
// tag::clazz[]
@Singleton // <1>
class CustomInterceptor extends ServerInterceptor, Ordered: // <2>

  override def interceptCall[T, R](call: ServerCall[T, R],
                                   headers: Metadata,
                                   next: ServerCallHandler[T, R]): ServerCall.Listener[T] =
    // end::clazz[]
    CustomInterceptor.Intercepted.add(call.getMethodDescriptor.getFullMethodName)
    // tag::clazz[]
    next.startCall(call, headers)

  override def getOrder: Int = 10 // <3>
// end::clazz[]

object CustomInterceptor:
  val Intercepted: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()
