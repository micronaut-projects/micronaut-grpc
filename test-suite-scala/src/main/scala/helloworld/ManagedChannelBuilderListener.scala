package helloworld

// tag::imports[]
import io.grpc.ManagedChannelBuilder
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.context.event.BeanCreatedEventListener
import jakarta.inject.Singleton
// end::imports[]
import io.micronaut.context.annotation.Requires

@Requires(property = "spec.name", value = "ManagedChannelBuilderListenerTest")
// tag::clazz[]
@Singleton
class ManagedChannelBuilderListener extends BeanCreatedEventListener[ManagedChannelBuilder[?]]:

  override def onCreated(event: BeanCreatedEvent[ManagedChannelBuilder[?]]): ManagedChannelBuilder[?] =
    val channelBuilder = event.getBean
    channelBuilder.maxInboundMessageSize(1024)
    channelBuilder
// end::clazz[]
