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
    implementation(libs.nimbus.jose.jwt)                // checks the access tokens with Account's JWKS (GW-02)
    implementation(libs.spring.boot.starter.data.redis.reactive)   // the rate-limit counters in Gateway Redis (GW-03)
    implementation(libs.resilience4j.circuitbreaker)   // stops trying Gateway Redis during an outage (GW-03)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(testFixtures(project(":libs:platform-base")))   // @ApiTest (PLT-09 coverage)
    testImplementation(libs.rest.assured)
    testImplementation(libs.wiremock.standalone)   // one stub server stands in for every target (A-30)
    testImplementation(libs.testcontainers.junit)  // a real Gateway Redis for the rate_limit script (GW-03)
}

// The route table generated from the contracts (deploy/ci/gen-gateway-routes.py) goes into the jar, so an image
// always routes what the contracts of its own commit say.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.layout.projectDirectory.file("deploy/gateway/routes.generated.yaml")) { into("sparta/gateway") }
}
