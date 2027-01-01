// The Engagement service (ENG-01), made from the PLT-01 template. See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA engagement service"

dependencies {
    implementation(project(":libs:platform-starter"))
    implementation(project(":libs:platform-web"))       // the API conventions (CON-04)
    implementation(project(":libs:platform-listener"))  // Account's and Video's events (ENG-01, PLT-05)
    implementation(project(":libs:platform-copy"))      // user_copy, video_copy and their resyncs (ENG-01, PLT-06)
    implementation(project(":libs:platform-outbox"))    // engagement.* in the same transaction as the change (ENG-03)
    implementation(project(":libs:platform-jobs"))      // the purge of unliked rows (ENG-09)
    implementation(project(":libs:contracts-grpc"))     // the sync calls' messages (ENG-01)
    implementation(project(":libs:platform-grpc-client")) // the calls it makes, with their policies: the two syncs
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.rest.assured)
    testImplementation(testFixtures(project(":libs:platform-starter")))
    testImplementation(testFixtures(project(":libs:platform-jobs")))   // PurgeChecks (ENG-09)
    testImplementation(libs.testcontainers.localstack)  // SQS: the account and video events queues
    testImplementation(libs.spring.cloud.aws.starter.sqs) // the tests make the queues and send to them
    testImplementation(libs.spring.cloud.aws.starter.sns) // the engagement events topic, for the outbox relay (ENG-03)
    testImplementation(project(":libs:contracts-test"))  // EventExamples, GrpcStub (stand-in Account and Video)
}
