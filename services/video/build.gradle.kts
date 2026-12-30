// The Video service (VID-01), made from the PLT-01 template. See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA video service"

dependencies {
    implementation(project(":libs:platform-starter"))
    implementation(project(":libs:platform-web"))       // the API conventions (CON-04)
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
}
