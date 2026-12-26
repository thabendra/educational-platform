// libs/platform-base (GW-01): what every SPARTA service gets, MVC or WebFlux (the gateway).
// The settings defaults from contracts/config/config-catalogue.yaml and the platform rules (ports, shutdown, probes,
// UTC: SpartaEnvironmentPostProcessor), and the JSON log line with masking (SpartaJsonLogFormatter, LogMasking).
// MVC services get it through libs/platform-starter; the gateway uses it directly. Its tests are in platform-starter.
// Test fixtures: @ApiTest and @AccessTest (PLT-09), which deploy/ci/test-coverage.py reads in every service's tests,
// the gateway's included; plain annotations, so no MVC or WebFlux comes with them.
plugins {
    id("sparta.java-library")
    `java-test-fixtures`
}

description = "SPARTA platform base"

dependencies {
    api(libs.spring.boot.starter)           // EnvironmentPostProcessor, structured logging, Logback, SnakeYAML
}

// The shared settings catalogue travels inside the jar, so every service reads the same defaults.
val contractsDir = rootProject.layout.projectDirectory.dir("contracts")
tasks.named<ProcessResources>("processResources") {
    from(contractsDir.file("config/config-catalogue.yaml")) { into("sparta/contracts") }
}
