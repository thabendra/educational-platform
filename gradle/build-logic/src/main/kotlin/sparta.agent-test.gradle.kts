// Tests with the real OpenTelemetry Java agent (PLT-08). Tests tagged "agent" leave `test` and run in
// `agentTest`, in a JVM started like the image starts it: -javaagent plus deploy/docker/otel-agent.properties.
// They export to a collector in Testcontainers (OtelCollector in platform-starter's test fixtures) on a free
// port that this task picks and passes as -Dotel.exporter.otlp.endpoint and -Dsparta.test.otlp-port.
// `check` runs agentTest too.
//
// Use it next to sparta.java-service or sparta.java-library:
//     plugins { id("sparta.agent-test") }

import java.net.ServerSocket
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test

plugins {
    java
}

val catalog = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")

val otelAgentForTests = configurations.create("otelAgentForTests") {
    isTransitive = false
    isCanBeConsumed = false
}
dependencies.add(otelAgentForTests.name, catalog.findLibrary("opentelemetry-javaagent").get())

val agentProperties = rootProject.layout.projectDirectory.file("deploy/docker/otel-agent.properties").asFile
val serviceName = project.name

tasks.named("test", Test::class.java) {
    useJUnitPlatform { excludeTags("agent") }
}

val agentTest = tasks.register("agentTest", Test::class.java) {
    description = "Runs the tests tagged 'agent' with the OpenTelemetry Java agent attached (PLT-08)."
    group = "verification"
    val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
    testClassesDirs = sourceSets.getByName("test").output.classesDirs
    classpath = sourceSets.getByName("test").runtimeClasspath
    useJUnitPlatform { includeTags("agent") }
    shouldRunAfter("test")
    inputs.files(otelAgentForTests)
    inputs.file(agentProperties)
    inputs.dir(rootProject.layout.projectDirectory.dir("deploy/helm/otel-collector"))
    doFirst {
        val port = ServerSocket(0).use { it.localPort }
        systemProperty("sparta.test.otlp-port", port)
        jvmArgs(
            "-javaagent:${otelAgentForTests.singleFile.absolutePath}",
            "-Dotel.javaagent.configuration-file=${agentProperties.absolutePath}",
            "-Dotel.exporter.otlp.endpoint=http://localhost:$port",
            "-Dotel.service.name=$serviceName",
            "-Dotel.resource.attributes=service.version=agent-test,deployment.environment=test",
            // Fast exports, so a test sees its data within a second or two.
            "-Dotel.metric.export.interval=1000",
            "-Dotel.bsp.schedule.delay=200",
            "-Dotel.blrp.schedule.delay=200",
        )
    }
}

tasks.named("check") { dependsOn(agentTest) }
