// The Video service (VID-01), made from the PLT-01 template. See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA video service"

dependencies {
    implementation(project(":libs:platform-starter"))
    implementation(project(":libs:platform-web"))       // the API conventions (CON-04)
    implementation(project(":libs:platform-listener"))  // Account's events on sparta-video--account-events (VID-01, PLT-05)
    implementation(project(":libs:platform-copy"))      // vendor_copy and its resync (VID-01, PLT-06)
    implementation(project(":libs:platform-outbox"))    // process.video and video.* in the same transaction (VID-04)
    implementation(project(":libs:platform-jobs"))      // the daily jobs and retention purges (VID-16, VID-22, VID-24)
    implementation(project(":libs:contracts-grpc"))     // the services Video serves: VideoLookupService (VID-02)
    implementation(project(":libs:platform-grpc-client")) // the calls it makes, with their policies: Account's sync
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.data.redis) // Video Redis: the upload credentials (VID-02, A-12)
    implementation(libs.spring.cloud.aws.starter.s3)    // sparta-raw: multipart uploads and presigned URLs (VID-02)
    implementation(libs.aws.cloudfront)                 // CloudFrontUtilities: the signed stream cookies (VID-10, D152)
    implementation(libs.caffeine)                       // the 5 s AVAILABLE cache of the position saves (VID-11, D158)
    implementation(libs.resilience4j.circuitbreaker)    // the feed cache's Redis breaker (VID-13, D163)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.rest.assured)
    testImplementation(testFixtures(project(":libs:platform-starter")))
    testImplementation(testFixtures(project(":libs:platform-jobs")))   // PurgeChecks (VID-24)
    testImplementation(libs.testcontainers.localstack)  // SQS: the account events queue; S3: sparta-raw
    testImplementation(libs.spring.cloud.aws.starter.sqs) // the tests make the queue and send to it
    testImplementation(libs.spring.cloud.aws.starter.sns) // the video events topic, read through a test queue (VID-04)
    testImplementation(project(":libs:contracts-test"))  // EventExamples, GrpcStub (a stand-in Account)
}
