// hello: the sample service that proves the PLT-01 template works.
plugins {
    id("sparta.java-service")
    id("sparta.agent-test")   // ObservabilityAgentTest runs with the OpenTelemetry agent (PLT-08)
}

description = "SPARTA hello sample service"

dependencies {
    implementation(project(":libs:platform-starter"))
    implementation(project(":libs:platform-jobs"))          // scheduled jobs: the sample purge (PLT-07)
    implementation(project(":libs:platform-grpc-client"))   // GrpcClients: GET /hello/grpc calls HelloService (CON-02)
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)
    implementation("org.apache.commons:commons-text:1.9")   // PLT-09 AC-8 demo: CVE-2022-42889, fixed in 1.10.0

    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.rest.assured)
    testImplementation(testFixtures(project(":libs:platform-starter")))
    testImplementation(testFixtures(project(":libs:platform-jobs")))   // PurgeChecks
}
