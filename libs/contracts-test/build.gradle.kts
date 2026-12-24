// libs/contracts-test (CON-01): test helpers for the event contract, added with testImplementation only.
// EventContract.assertValid(type, json) checks a message against its schema in contracts/asyncapi/events.yaml;
// EventExamples.of(type) and withUnknownField(type) give a valid example message of every type, built from the same
// schema. events.yaml is copied into the jar, so every test that has this library checks against the current contract.
plugins {
    id("sparta.java-library")
}

description = "SPARTA event contract test helpers"

dependencies {
    // JSON-schema check (draft 2020-12), pinned in libs.versions.toml; brings the Jackson 2 tree it validates.
    implementation(libs.json.schema.validator)
    implementation(libs.snakeyaml)              // events.yaml uses YAML anchors; SnakeYAML resolves them

    // AC-6: the examples read into the generated records with the lenient mapper's setting (Jackson 3).
    testImplementation(project(":libs:contracts-events"))
    testImplementation(libs.jackson.databind)
}

val eventsContract = rootProject.layout.projectDirectory.file("contracts/asyncapi/events.yaml")
tasks.named<ProcessResources>("processResources") {
    from(eventsContract) { into("sparta/contracts") }
}
