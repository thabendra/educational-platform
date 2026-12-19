// Shared Java setup for every SPARTA module (libraries and services):
// Java 25 toolchain, Spring Boot BOM, warnings are errors, JUnit, one Docker test task at a time.
// Versions come only from gradle/libs.versions.toml.
//
// Written with the plain Gradle API (extensions.configure, dependencies.add, Property.set) instead of
// generated accessors such as java { } or implementation(...), so the IDE resolves every line even
// before Gradle has generated the accessors.

import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion

plugins {
    java
}

val catalog = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")

fun lib(alias: String): Provider<MinimalExternalModuleDependency> =
    catalog.findLibrary(alias).orElseThrow { GradleException("No library '$alias' in libs.versions.toml") }

val boms = listOf("spring-boot-dependencies", "spring-grpc-dependencies", "spring-cloud-aws-dependencies")

group = "com.sparta"

extensions.configure(JavaPluginExtension::class.java) {
    toolchain.languageVersion.set(JavaLanguageVersion.of(catalog.findVersion("java").get().requiredVersion))
}

dependencies {
    for (bom in boms) {
        val bomPlatform = platform(lib(bom))
        for (configuration in listOf("implementation", "annotationProcessor", "testImplementation", "testAnnotationProcessor")) {
            add(configuration, bomPlatform)
        }
    }
    add("testImplementation", lib("spring-boot-starter-test"))
    add("testRuntimeOnly", lib("junit-platform-launcher"))

    // Security floors for libraries that come in through other libraries (Trivy, PLT-01 AC-10).
    constraints {
        add("implementation", lib("guava")) { because("CVE-2026-102554 in 33.4.8") }
    }
}

plugins.withId("java-test-fixtures") {
    dependencies {
        for (bom in boms) {
            add("testFixturesImplementation", platform(lib(bom)))
        }
    }
}

tasks.withType(JavaCompile::class.java).configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-processing,-serial", "-Werror"))
}

/**
 * A lock for test tasks: with org.gradle.parallel=true several test JVMs would start Testcontainers at
 * the same moment, and on Windows Docker's named pipe then refuses one of them, which fails that whole
 * test task with "Could not find a valid Docker environment". Test tasks take turns; the rest of the
 * build stays parallel. (Declared here, not in its own file, so the IDE resolves it in this script.)
 */
abstract class DockerTestsLock : BuildService<BuildServiceParameters.None>

val dockerTests = gradle.sharedServices.registerIfAbsent<DockerTestsLock, BuildServiceParameters.None>(
    "dockerTests", DockerTestsLock::class.java
) {
    maxParallelUsages.set(1)
}

tasks.withType(Test::class.java).configureEach {
    useJUnitPlatform()
    systemProperty("user.timezone", "UTC")
    // Tests that read files outside their module (for example deploy/helm/otel-collector, PLT-08) find the repo here.
    systemProperty("sparta.repo-root", rootProject.projectDir.absolutePath)
    usesService(dockerTests)
}
