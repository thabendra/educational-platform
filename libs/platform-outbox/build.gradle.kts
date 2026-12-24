// libs/platform-outbox (PLT-04): events written in the same transaction as the change (the outbox pattern,
// A-15, §8.3), and the relay on every pod that sends them to SNS / SQS (and notice emails to SES) at least once.
// Services that send events add this library; the platform starter then adds classpath:db/outbox to Flyway.
plugins {
    id("sparta.java-library")
    id("sparta.agent-test")   // OutboxAgentTest: one traceparent with the OpenTelemetry agent attached (PLT-08 AC-10)
}

description = "SPARTA platform outbox"

dependencies {
    api(project(":libs:platform-starter"))  // Ids, the lenient JSON mapper, the request id of the log context
    api(project(":libs:contracts-events"))  // EventTypes and the payload records of the typed add (CON-01)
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
    testImplementation(testFixtures(project(":libs:platform-starter")))   // OtelCollector (PLT-08)
    // The contract check: a sent message, Envelope and payload, against contracts/asyncapi/events.yaml (CON-01).
    testImplementation(project(":libs:contracts-test"))
    testRuntimeOnly(libs.postgresql)
}

// The 10,000-row backlog target (performance tag) runs on its own, on a quiet machine:
//   ./gradlew :libs:platform-outbox:performanceTest
// In `test` (and so `check`) its timing would depend on everything else the build runs at the same time.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("performance") }
}
val performanceTest = tasks.register<Test>("performanceTest") {
    description = "Runs the outbox performance target (a 10,000-row backlog drains in 20 s or less)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("performance") }
}
