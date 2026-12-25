// libs/platform-copy (PLT-06): read-only copies of another service's data (§8.3). A feature spec declares its copy
// table once (CopyTable); events and the resync job write it with Copies, a version-checked upsert, so only newer
// versions change a row. ResyncJob fills or repairs a copy from the owner's sync call (SyncSource), one pod at a time.
// The resync runs at start-up when the copy is empty (ResyncJobs), weekly (PLT-07's scheduler) and on demand
// (POST /actuator/resync/{table}, management port).
// Services with copies add this library and classpath:db/copy (and db/jobs, for the resync's lease) to their Flyway
// locations.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform copy tables"

dependencies {
    api(project(":libs:platform-jobs"))   // ResyncJob takes a JobLock (one pod at a time, PLT-07); brings Spring Boot's
                                          // auto-configuration (CopyAutoConfiguration, CopyProperties)
    api(libs.spring.jdbc)                 // Copies takes a JdbcTemplate; a page is one transaction (spring-tx)
    api(libs.micrometer.core)             // and a MeterRegistry
    implementation(libs.slf4j.api)

    // A real PostgreSQL with the copy trigger, job_lock and test copy tables (test_copy, the spec's test data), and
    // the owner as an in-process gRPC server built from the real protos (A-30).
    testImplementation(project(":libs:contracts-grpc"))
    testImplementation(project(":libs:contracts-events"))   // the contract test: event fields vs sync fields
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.spring.boot.starter.jdbc)   // the auto-configuration tests: a real DataSource
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}
