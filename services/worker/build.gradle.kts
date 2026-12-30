// The processing Worker (WRK specs): takes process.video jobs from SQS sparta-jobs and prepares the streams with FFmpeg.
// Made from services/_template (PLT-01), without its database: the Worker has no database, no Redis and no API of
// its own, only the management port (health, metrics). Like the gateway it uses libs/platform-base (settings
// defaults, platform rules, JSON logs), not the MVC platform-starter. See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA worker service"

dependencies {
    implementation(project(":libs:platform-base"))
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.webmvc)     // only the web server of the management port
    implementation(project(":libs:contracts-events"))   // ProcessVideo, the job message of events.yaml (CON-01)
    implementation(libs.spring.cloud.aws.starter.sqs)   // receives from sparta-jobs: the plain SqsAsyncClient (WRK-01)
    implementation(libs.spring.cloud.aws.starter.s3)    // sparta-raw and sparta-media: the plain S3Client (WRK-01)
    implementation(libs.aws.s3.transfer.manager)       // the stream upload, many PUTs at once (WRK-05, §5.2)
    implementation(libs.aws.crt)                        // its CRT S3 client (native, reused connections)
    implementation(libs.jackson.databind)
    implementation(libs.uuid.creator)                   // the result's eventId: a UUIDv7, like platform-core's Ids
    implementation(libs.opentelemetry.api)              // the job's span and the result's traceparent (WRK-06)

    annotationProcessor(libs.spring.boot.configuration.processor)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.rest.assured)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.localstack)  // a real SQS queue: heartbeat, release, shutdown
    testImplementation(libs.opentelemetry.sdk.testing)  // spans in memory: the trace from the job to its result
    testImplementation(project(":libs:contracts-test"))  // EventContract: the test messages against events.yaml
}

// The CRT S3 client loads native code: allowed, as in the chart's JDK_JAVA_OPTIONS (Java 25 warns, later refuses).
tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // A crash in native code writes its report where CI uploads the test reports (test-reports-worker).
    jvmArgs("-XX:ErrorFile=${layout.buildDirectory.get().asFile}/reports/tests/hs_err_pid%p.log")
}
tasks.withType<JavaExec>().configureEach {   // bootRun
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
