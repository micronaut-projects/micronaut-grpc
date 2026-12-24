import { Singleton } from "java:jakarta.inject";

@Singleton
export class GreetingService {

    sayHello(name: string): string {
        return `Hello ${name}`;
    }
}
