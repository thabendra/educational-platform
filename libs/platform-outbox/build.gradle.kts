// libs/platform-outbox (PLT-04): events written in the same transaction as the change (the outbox pattern,
// A-15, §8.3), and later the relay that sends them to SNS / SQS at least once.
// Services that send events add this library; the platform starter then adds classpath:db/outbox to Flyway.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform outbox"

dependencies {
    api(project(":libs:platform-starter"))  // Ids, the lenient JSON mapper, the request id of the log context
    api(libs.spring.jdbc)                   // the writer runs its SQL through a NamedParameterJdbcTemplate
    implementation(libs.slf4j.api)

    // A real PostgreSQL migrated by Flyway with db/common and db/outbox, like a sending service.
    testImplementation(libs.spring.boot.starter.jdbc)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}
