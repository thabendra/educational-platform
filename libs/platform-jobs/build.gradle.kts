// libs/platform-jobs (PLT-07): scheduled work that runs on one pod at a time.
// The job lock (a lease row per job in the service's own job_lock table), and later the @SpartaJob
// scheduler, the batched PurgeJob, job metrics and the /actuator/jobs endpoint.
// Services with jobs add this library and classpath:db/jobs to their Flyway locations.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform jobs"

dependencies {
    api(project(":libs:platform-core"))
    api(libs.spring.jdbc)                   // JobLock takes a JdbcTemplate
    implementation(libs.slf4j.api)

    // A real PostgreSQL: several JobLock instances on one database act as several pods.
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}
