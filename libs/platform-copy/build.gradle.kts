// libs/platform-copy (PLT-06): read-only copies of another service's data (§8.3). A feature spec declares its copy
// table once (CopyTable); events and the resync job write it with Copies, a version-checked upsert, so only newer
// versions change a row. Later: the resync job, the management endpoint.
// Services with copies add this library and classpath:db/copy to their Flyway locations.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform copy tables"

dependencies {
    api(libs.spring.jdbc)           // Copies takes a JdbcTemplate
    api(libs.micrometer.core)       // and a MeterRegistry

    // A real PostgreSQL with the copy trigger and a test copy table (test_copy, the spec's test data).
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}
