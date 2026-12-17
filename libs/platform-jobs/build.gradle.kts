// libs/platform-jobs (PLT-07): scheduled work that runs on one pod at a time.
// The job lock (a lease row per job in the service's own job_lock table), and later the @SpartaJob
// scheduler, the batched PurgeJob (PurgeRegistration, PurgeRunner), job metrics and the /actuator/jobs endpoint.
// Services with jobs add this library and classpath:db/jobs to their Flyway locations.
plugins {
    id("sparta.java-library")
    `java-test-fixtures`
}

description = "SPARTA platform jobs"

dependencies {
    api(project(":libs:platform-core"))
    api(libs.spring.jdbc)                   // JobLock takes a JdbcTemplate
    api(libs.spring.boot.autoconfigure)     // @ConfigurationProperties, SmartLifecycle, the cron scheduler
    api(libs.micrometer.core)               // JobMetrics takes a MeterRegistry
    api(libs.spring.boot.starter.actuator)  // the jobs management endpoint
    implementation(libs.slf4j.api)

    // Test fixtures (src/testFixtures): PurgeChecks (index exists, newer rows stay) for the tests of every
    // service with purges: testImplementation(testFixtures(project(":libs:platform-jobs"))). Needs only the api above.

    // A real PostgreSQL: several JobLock instances on one database act as several pods.
    testImplementation(libs.spring.boot.starter.jdbc)       // the auto-configuration test: a real DataSource
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}
