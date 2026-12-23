package helloworld

import jakarta.inject.Singleton

@Singleton
class GreetingService:

  def sayHello(name: String): String = s"Hello $name"
