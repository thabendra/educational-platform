// libs/platform-web (CON-04): the shared rules of every external API, on top of platform-starter.
// Now: the JSON-only check of request bodies, TextNormalizer, CursorCodec and PageArgs, and the idempotency_record
// store with @Idempotent on REST and gRPC (the platform starter adds classpath:db/web to Flyway).
// Every service adds this library; services/_template has it, so a new service starts with it.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform web conventions"

dependencies {
    api(project(":libs:platform-starter"))   // ErrorReplies, RequestIds, the Spring MVC and JSON setup
    api(libs.spring.jdbc)                     // the idempotency_record store, in the operation's transaction
    // The daily idempotency purge (PLT-07) is registered only in services that have platform-jobs.
    compileOnly(project(":libs:platform-jobs"))
    // The Redis idempotency store, in services that have Redis (they add spring-boot-starter-data-redis).
    compileOnly(libs.spring.boot.starter.data.redis)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    // A real PostgreSQL migrated by Flyway with db/web, like a service with idempotent operations.
    testImplementation(libs.spring.boot.starter.jdbc)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":libs:platform-jobs"))
    testImplementation(testFixtures(project(":libs:platform-jobs")))   // PurgeChecks
    // @Idempotent on gRPC: a real generated service (AccountService) on an in-process server.
    testImplementation(project(":libs:contracts-grpc"))
    testImplementation(libs.grpc.inprocess)
    // @Idempotent(store = REDIS): a real Redis in Testcontainers.
    testImplementation(libs.spring.boot.starter.data.redis)
    testRuntimeOnly(libs.postgresql)
}
