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
    // The nightly purges of published and given-up rows (PLT-07's PurgeJob); brings db/jobs (job_lock) along.
    implementation(project(":libs:platform-jobs"))
    implementation(libs.micrometer.core)    // outbox_* metrics
    // The SNS, SQS and SES clients, set up from spring.cloud.aws.* (region, endpoint: LocalStack locally).
    implementation(libs.spring.cloud.aws.starter.sns)
    implementation(libs.spring.cloud.aws.starter.sqs)
    implementation(libs.spring.cloud.aws.starter.ses)   // email rows (Account's notice emails, §5.6)
    implementation(libs.slf4j.api)

    // A real PostgreSQL migrated by Flyway with db/common and db/outbox, like a sending service.
    testImplementation(libs.spring.boot.starter.jdbc)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // LocalStack: a real SNS topic with a test SQS queue subscribed, and the sparta-jobs queue.
    testImplementation(libs.testcontainers.localstack)
    // PurgeChecks (index exists, newer rows stay) for the outbox purges; a Prometheus scrape for the metric names.
    testImplementation(testFixtures(project(":libs:platform-jobs")))
    testImplementation(libs.micrometer.registry.prometheus)
    // A real OpenTelemetry SDK that keeps spans in memory: the trace from request to message (AC-10).
    testImplementation(libs.opentelemetry.sdk.testing)
    testRuntimeOnly(libs.postgresql)
}
