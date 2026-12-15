// A deployable SPARTA service (PLT-01): Java 25, Spring Boot 4, layered boot jar with build info,
// and the OpenTelemetry Java agent ready for the image (deploy/docker/Dockerfile.service).
//
// Use it in services/<name>/build.gradle.kts:
//     plugins { id("sparta.java-service") }

plugins {
    id("sparta.java-conventions")
    id("org.springframework.boot")
}

val libs = the<VersionCatalogsExtension>().named("libs")

// The image build passes the commit id (GIT_COMMIT); local builds say "local".
val commitId = providers.environmentVariable("GIT_COMMIT").orElse("local")

springBoot {
    buildInfo {
        properties {
            name = project.name.removeSuffix("-service")
            excludes = setOf("time") // keeps the jar the same for the same commit
            additional = commitId.map { mapOf("commitId" to it) }
        }
    }
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "app.jar"
    layered { }
}

// UTC everywhere (PLT-03), also for ./gradlew bootRun on a laptop in another zone.
tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs("-Duser.timezone=UTC")
}

tasks.named<Jar>("jar") {
    enabled = false // only the boot jar is built
}

// The OpenTelemetry agent is a plain dependency, so its version lives in libs.versions.toml
// and Gradle checks it like any other download.
val otelAgent by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    otelAgent(libs.findLibrary("opentelemetry-javaagent").get())
}

val copyOtelAgent by tasks.registering(Copy::class) {
    description = "Copies the OpenTelemetry Java agent next to the boot jar for the image."
    from(otelAgent)
    into(layout.buildDirectory.dir("otel"))
    rename { "opentelemetry-javaagent.jar" }
}

tasks.named("bootJar") { finalizedBy(copyOtelAgent) }
