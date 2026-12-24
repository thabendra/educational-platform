// libs/platform-listener (PLT-05): the listener base of every service that receives events or jobs.
// A handler runs at most once per eventId and consumer: processed_events is written first, in the same transaction
// as the handler's work (§8.3). Services that listen add this library; the platform starter then adds
// classpath:db/listener to Flyway.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform listener"

dependencies {
    api(project(":libs:platform-starter"))  // Ids, the lenient JSON mapper, the request id of the log context
    api(project(":libs:contracts-events"))  // Envelope<T>, the payload records, EventTypes and Channels (CON-01)
    api(libs.spring.jdbc)                   // the processed_events insert and the handler's transaction
    implementation(libs.slf4j.api)
    // The nightly purge of processed_events (PLT-07's PurgeJob); brings db/jobs (job_lock) along.
    implementation(project(":libs:platform-jobs"))
    implementation(libs.micrometer.core)    // listener_* metrics
    implementation(libs.snakeyaml)          // reads the bundled events.yaml (it uses YAML anchors)
    // The SQS client, set up from spring.cloud.aws.* (region, endpoint: LocalStack locally).
    implementation(libs.spring.cloud.aws.starter.sqs)

    // A real PostgreSQL migrated by Flyway with db/common and db/listener, like a listening service.
    testImplementation(libs.spring.boot.starter.jdbc)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // LocalStack: real SQS queues with a DLQ and a redrive policy.
    testImplementation(libs.testcontainers.localstack)
    // PurgeChecks (index exists, newer rows stay) for the processed_events purge; a Prometheus scrape for the names.
    testImplementation(testFixtures(project(":libs:platform-jobs")))
    testImplementation(libs.micrometer.registry.prometheus)
    // A real OpenTelemetry SDK that keeps spans in memory: the trace from the sender to the handler (AC-12).
    testImplementation(libs.opentelemetry.sdk.testing)
    // End to end: PLT-04's outbox is the real sender (outbox → relay → SNS → SQS → this listener).
    testImplementation(project(":libs:platform-outbox"))
    testImplementation(libs.spring.cloud.aws.starter.sns)
    testImplementation(project(":libs:contracts-test"))   // EventExamples: real messages of events.yaml (CON-01)
    testRuntimeOnly(libs.postgresql)
}

// The performance target (1,000 events through one queue at concurrency 5 in 30 s or less) runs on its own, on a
// quiet machine:   ./gradlew :libs:platform-listener:performanceTest
// In `test` (and so `check`) its timing would depend on everything else the build runs at the same time.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("performance") }
}
tasks.register<Test>("performanceTest") {
    description = "Runs the listener performance target (1,000 events at concurrency 5 in 30 s or less)."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("performance") }
}

// The event contract travels inside the jar, so every service reads the same queues, types, maxReceiveCount,
// batch size and concurrency (QueueContract).
val eventsContract = rootProject.layout.projectDirectory.file("contracts/asyncapi/events.yaml")
tasks.named<ProcessResources>("processResources") {
    from(eventsContract) { into("sparta/contracts") }
}
