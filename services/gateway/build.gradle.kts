// The API gateway (GW-01): the one public entry for API traffic (A-20). Spring Cloud Gateway on WebFlux, so it uses
// libs/platform-base (settings defaults, platform rules, JSON logs) and platform-core (error codes), not the MVC
// platform-starter. No database. See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA gateway"

dependencies {
    implementation(platform(libs.spring.cloud.dependencies))   // only here, so no other build gets Spring Cloud
    implementation(project(":libs:platform-base"))
    implementation(project(":libs:platform-core"))
    implementation(libs.spring.cloud.starter.gateway.server.webflux)
    implementation(libs.spring.boot.starter.actuator)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.rest.assured)
}
