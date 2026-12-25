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
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    java
    jacoco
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

    securityFloors("implementation")
}

/**
 * Security floors for libraries that come in through other libraries (Trivy, PLT-01 AC-10), on a configuration
 * and everything that extends it. Test fixtures have their own (see below): Trivy scans every locked configuration.
 */
fun securityFloors(configuration: String) {
    dependencies.constraints {
        add(configuration, lib("guava")) { because("CVE-2026-102554 in 33.4.8") }
        add(configuration, lib("httpclient5")) { because("CVE-2026-40542 in 5.6") }
        add(configuration, lib("httpcore5")) { because("CVE-2026-54399 in 5.4 and 5.4.2") }
        add(configuration, lib("httpcore5-h2")) { because("CVE-2026-54428 in 5.4") }
    }
}

plugins.withId("java-test-fixtures") {
    dependencies {
        for (bom in boms) {
            add("testFixturesImplementation", platform(lib(bom)))
        }
    }
    // testFixturesCompileOnly libraries (Flyway, the starter-test) brought Guava's android build 33.4.8.
    securityFloors("testFixturesImplementation")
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

// ── Coverage (PLT-09, NFR-MA-10): at least 70 % of the lines of business logic ────────────────────────────────
// Every Test task (test, agentTest) records coverage; `check` fails below 70 %. Not business logic, so not counted:
// the application class, Spring configuration and settings classes, DTOs, and any code generated into
// build/generated/sources (error codes, gRPC stubs ...).
extensions.configure(JacocoPluginExtension::class.java) {
    toolVersion = catalog.findVersion("jacoco").get().requiredVersion
}

val coverageExclusions = listOf(
    "**/*Application.class", "**/*Configuration.class", "**/*Configuration$*.class",
    "**/*Properties.class", "**/*Properties$*.class", "**/config/**", "**/dto/**",
)
val generatedSources = layout.buildDirectory.dir("generated/sources")
val coverageTests = tasks.matching { it.name == "test" || it.name == "agentTest" }

/** Classes to measure: main classes minus the exclusions and minus everything compiled from generated sources. */
val measuredClasses = files(provider {
    val generated = generatedSources.get().asFile
    val generatedClasses = if (!generated.isDirectory) emptyList() else generated.walkTopDown()
        .filter { it.isFile && it.extension == "java" && !it.path.contains("annotationProcessor") }
        .flatMap { source ->
            val relative = source.relativeTo(generated).invariantSeparatorsPath   // <task>/java/main/com/...
            val className = relative.split("/").drop(3).joinToString("/").removeSuffix(".java")
            listOf("$className.class", "$className$*.class")
        }.toList()
    extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java).getByName("main").output.classesDirs
        .map { dir -> fileTree(dir) { exclude(coverageExclusions + generatedClasses) } }
})

tasks.named("jacocoTestReport", JacocoReport::class.java) {
    dependsOn(coverageTests)
    executionData.setFrom(fileTree(layout.buildDirectory.dir("jacoco")) { include("*.exec") })
    classDirectories.setFrom(measuredClasses)
    reports {
        xml.required.set(true)       // for SonarQube (PLT-09 sonar job)
        html.required.set(true)
    }
}

tasks.named("jacocoTestCoverageVerification", JacocoCoverageVerification::class.java) {
    dependsOn(coverageTests)
    executionData.setFrom(fileTree(layout.buildDirectory.dir("jacoco")) { include("*.exec") })
    classDirectories.setFrom(measuredClasses)
    onlyIf("has coverage data") { executionData.files.any { it.isFile } }
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.70".toBigDecimal()
            }
        }
    }
    finalizedBy("jacocoTestReport")
}

tasks.named("check") { dependsOn("jacocoTestCoverageVerification") }

// ── Dependency locking (PLT-09, NFR-SE-11): exact versions in gradle.lockfile ─────────────────────────────────
// Builds and the Trivy scan see the same versions. A version that differs from the lockfile fails the build.
// Update after changing a version:   ./gradlew resolveAndLockAll --write-locks
dependencyLocking {
    lockAllConfigurations()
}

tasks.register("resolveAndLockAll") {
    description = "Resolves every configuration; with --write-locks it writes gradle.lockfile."
    group = "help"
    notCompatibleWithConfigurationCache("resolves configurations at execution time")
    doFirst {
        require(gradle.startParameter.isWriteDependencyLocks) { "Run with --write-locks" }
    }
    doLast {
        configurations.filter { it.isCanBeResolved }.forEach { it.resolve() }
    }
}

// ── Every dependency file in the Gradle cache, before the build (CI) ──────────────────────────────────────────
// CI's Gradle cache is saved on main, keeping only the files that build used (setup-gradle cache-cleanup). A task
// that came from the build cache needs none of its tools, so they dropped out of it: protoc, for one. A change
// to build-logic or the protos then runs generateProto on a pull request, which downloads protoc from Maven
// Central, and Central answers CI runners with 429 Too Many Requests. This task resolves every configuration with
// its files, the tools' too, so main's cache keeps them all; on a pull request they are all there and nothing is
// downloaded, except a library the pull request adds or moves.
tasks.register("downloadDependencies") {
    description = "Puts the files of every configuration in the Gradle cache (CI runs it before the build)."
    group = "help"
    notCompatibleWithConfigurationCache("resolves configurations at execution time")
    doLast {
        configurations.filter { it.isCanBeResolved }.forEach { it.files }
    }
}
