package helloworld

import io.micronaut.runtime.Micronaut

object Application:

  def main(args: Array[String]): Unit =
    Micronaut.build(args*)
      .packages("helloworld")
      .mainClass(classOf[Application])
      .start()

class Application
