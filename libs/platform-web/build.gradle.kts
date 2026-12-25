// libs/platform-web (CON-04): the shared rules of every external API, on top of platform-starter.
// Now: the JSON-only check of request bodies. Next: TextNormalizer, CursorCodec and PageArgs, and @Idempotent
// with the idempotency_record table (services with idempotent operations add classpath:db/web to Flyway).
// Every service adds this library; services/_template has it, so a new service starts with it.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform web conventions"

dependencies {
    api(project(":libs:platform-starter"))   // ErrorReplies, RequestIds, the Spring MVC and JSON setup

    testImplementation(libs.spring.boot.starter.webmvc.test)
}
