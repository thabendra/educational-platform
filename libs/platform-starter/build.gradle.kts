// libs/platform-starter (PLT-01): what every SPARTA service gets by adding one dependency.
// Request id, error replies, health groups, JSON mappers, virtual threads, JPA rules, gRPC server,
// and, from libs/platform-base, JSON logs and the settings defaults from contracts/config/config-catalogue.yaml.
plugins {
    id("sparta.java-library")
    `java-test-fixtures`
}

description = "SPARTA platform starter"

dependencies {
    // Ids, common columns, SpartaException and the error mappers (PLT-03).
    api(project(":libs:platform-core"))
    api(project(":libs:platform-base"))     // settings defaults, platform rules, JSON logs (shared with the gateway)

    api(libs.spring.boot.starter.webmvc)
    api(libs.spring.boot.starter.actuator)
    api(libs.spring.boot.starter.validation)
    api(libs.spring.grpc.server.starter)
    api(libs.grpc.services)
    api(libs.springdoc.webmvc.api)
    api(libs.opentelemetry.api)

    // Database and Redis support switches on only in services that add these themselves.
    compileOnly(libs.spring.boot.starter.data.jpa)
    compileOnly(libs.spring.boot.starter.flyway)
    compileOnly(libs.spring.boot.starter.data.redis)

    annotationProcessor(libs.spring.boot.configuration.processor)

    // Test fixtures: ErrorSchema, shared by the tests of every service; OtelCollector and CollectorConfig (PLT-08)
    // for tests with the OpenTelemetry agent (sparta.agent-test).
    testFixturesApi(testFixtures(project(":libs:platform-base")))   // @ApiTest, @AccessTest (same package)
    testFixturesImplementation(libs.json.schema.validator)
    testFixturesApi(libs.testcontainers.junit)
    testFixturesImplementation(libs.snakeyaml)
    // MigrationUpgrade (PLT-09): Flyway, AssertJ and JUnit come from the service's own test classpath.
    testFixturesCompileOnly(libs.spring.boot.starter.flyway)
    testFixturesCompileOnly(libs.spring.boot.starter.test)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    // Database exceptions to throw in tests, without starting JPA.
    testImplementation(libs.spring.orm)
    testImplementation(libs.jakarta.persistence.api)
    testImplementation(libs.postgresql)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.spring.boot.starter.data.redis)   // the Redis command timeout (ACC-03)
    testImplementation(libs.graphql.java)       // CON-03 AC-5: one error through a real GraphQL schema
    testImplementation(libs.json.schema.validator)
    testImplementation(libs.flyway.postgresql)   // plain Flyway: MigrationUpgrade's out-of-order guard (CON-04)
}

// The settings catalogue travels in libs/platform-base's jar. (Error codes are compiled in: platform-core's ErrorCode.)
val contractsDir = rootProject.layout.projectDirectory.dir("contracts")
tasks.named<ProcessResources>("processTestFixturesResources") {
    from(contractsDir.file("openapi/common.yaml")) { into("sparta/contracts") }
}
// CON-03 AC-5: the GraphQL error and the WebSocket error frame are checked against their contracts.
tasks.named<ProcessResources>("processTestResources") {
    from(contractsDir.file("openapi/bff-api.yaml")) { into("sparta/contracts") }
    from(contractsDir.file("asyncapi/chat-websocket.yaml")) { into("sparta/contracts") }
}
