// libs/platform-core (PLT-03): the shared base every service's data and errors build on.
// Ids (UUIDv7), BaseEntity and the common columns, optimistic-update helpers, SpartaException,
// the ErrorCode enum generated from contracts/errors/error-catalogue.yaml, the REST and gRPC
// error mappers, and the shared SQL in db/common. platform-starter depends on it.
import sparta.errors.FrontendErrorsFile
import sparta.errors.GenerateErrorCodes

plugins {
    id("sparta.java-library")
}

description = "SPARTA platform core"

dependencies {
    implementation(libs.uuid.creator)
    api(libs.grpc.api)                      // ErrorCode.grpcCode() returns io.grpc.Status.Code
    api(libs.jackson.annotations)           // ErrorReply's JSON shape
    api(libs.grpc.protobuf)                 // google.rpc.Status and ErrorInfo for gRPC errors
    implementation(libs.jackson.databind)   // gRPC error details travel as one JSON text
    implementation(libs.slf4j.api)
    implementation(libs.micrometer.core)    // sparta_errors_total, counted in the mappers

    // BaseEntity and Constraints: only services that use JPA load them, and those bring these libraries.
    compileOnly(libs.spring.boot.starter.data.jpa)
    compileOnly(libs.postgresql)

    // A real PostgreSQL for the db/common tests (Flyway runs the shared SQL like a service would).
    testImplementation(libs.spring.boot.starter.data.jpa)
    testImplementation(libs.spring.boot.starter.flyway)
    testImplementation(libs.flyway.postgresql)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.grpc.stub)          // a real gRPC call, in memory (AC-8, AC-9)
    testImplementation(libs.grpc.inprocess)
    testRuntimeOnly(libs.postgresql)
}

// ErrorCode is generated from the catalogue on every build; it is never edited or committed (PLT-03).
val errorCatalogue = rootProject.layout.projectDirectory.file("contracts/errors/error-catalogue.yaml")
val generateErrorCodes = tasks.register<GenerateErrorCodes>("generateErrorCodes") {
    catalogue.set(errorCatalogue)
    packageName.set("com.sparta.platform.core.error")
    outputDir.set(layout.buildDirectory.dir("generated/sources/errorCodes/java/main"))
    typescriptFile.set(layout.buildDirectory.file("generated/errorCodes/errors.ts"))
}
sourceSets.main {
    java.srcDir(generateErrorCodes.flatMap { it.outputDir })
}

// The frontend's copy (CON-03 AC-4, W00-03) is committed, so the web app builds without Java. writeErrorsTs writes it
// (run it after changing the catalogue, then commit); checkErrorsTs, part of check, fails when it is stale or edited.
val frontendErrors = "frontend/src/base/api/generated/errors.ts"
fun FrontendErrorsFile.files() {
    generated.set(generateErrorCodes.flatMap { it.typescriptFile })
    committed.set(rootProject.layout.projectDirectory.file(frontendErrors))
    committedPath.set(frontendErrors)
}
tasks.register<FrontendErrorsFile>("writeErrorsTs") {
    description = "Writes $frontendErrors from the error catalogue."
    files()
    write.set(true)
}
val checkErrorsTs = tasks.register<FrontendErrorsFile>("checkErrorsTs") {
    description = "Fails when $frontendErrors is not what the error catalogue makes."
    files()
    write.set(false)
}
tasks.named("check") { dependsOn(checkErrorsTs) }

// The contract test compares the enum with the catalogue itself.
tasks.test {
    inputs.file(errorCatalogue)
    systemProperty("sparta.error-catalogue", errorCatalogue.asFile.absolutePath)
}
