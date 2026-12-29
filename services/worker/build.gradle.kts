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

    annotationProcessor(libs.spring.boot.configuration.processor)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.rest.assured)
}
