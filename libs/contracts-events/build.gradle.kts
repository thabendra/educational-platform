// libs/contracts-events (CON-01): the Java of contracts/asyncapi/events.yaml, generated on every build and never
// edited or committed. A record per event and work-queue message, Envelope<T>, EventType, EventTypes (typed constants
// for the outbox, EventTypes.Names for annotations) and Channels (topic and queue names). Senders and listeners use
// these instead of typing names, so a misspelt type, topic or field is a compile error.
import sparta.events.GenerateEvents

plugins {
    id("sparta.java-library")
}

description = "SPARTA event contracts"

dependencies {
    api(libs.jackson.annotations)           // the generated enums read and write their sent values

    testImplementation(libs.jackson.databind)
    testImplementation(libs.snakeyaml)      // the test reads events.yaml itself to compare (it uses YAML anchors)
}

val eventsContract = rootProject.layout.projectDirectory.file("contracts/asyncapi/events.yaml")
val generateEvents = tasks.register<GenerateEvents>("generateEvents") {
    contract.set(eventsContract)
    packageName.set("com.sparta.contracts.events")
    outputDir.set(layout.buildDirectory.dir("generated/sources/events/java/main"))
}
sourceSets.main {
    java.srcDir(generateEvents)
}

// The test compares the generated classes with events.yaml itself (AC-2).
tasks.test {
    inputs.file(eventsContract)
    systemProperty("sparta.events-contract", eventsContract.asFile.absolutePath)
}
