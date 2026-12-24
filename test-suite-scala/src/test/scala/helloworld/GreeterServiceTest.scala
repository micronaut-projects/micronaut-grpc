package helloworld

import io.micronaut.core.`type`.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.MediaType
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

import scala.compiletime.uninitialized

@MicronautTest
class GreeterServiceTest:

  @Inject
  @Client("/")
  var client: HttpClient = uninitialized

  @Test
  def testJsonOverHttp(): Unit =
    val response = client.toBlocking.retrieve(
      HttpRequest.POST("/grpc-json/GreeterService/sayHello", """{"name": "YourName"}""")
        .contentType(MediaType.APPLICATION_JSON),
      Argument.mapOf(classOf[String], classOf[String])
    )
    assertEquals("Hello, YourName", response.get("greeting"))
