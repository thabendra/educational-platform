// A deployable SPARTA service (PLT-01): Java 25, Spring Boot 4, layered boot jar with build info,
// and the OpenTelemetry Java agent ready for the image (deploy/docker/Dockerfile.service).
//
// Use it in services/<name>/build.gradle.kts:
//     plugins { id("sparta.java-service") }

import java.util.zip.ZipFile

plugins {
    id("sparta.java-conventions")
    id("org.springframework.boot")
    id("sparta.sonar")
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

// ── Migration upgrade check (PLT-09, database.migration_checks) ───────────────────────────────────────────────
// Before the tests, main's migrations (every libs/*/src/main/resources/db and this service's) are extracted from
// git into build/upgrade/main; MigrationUpgradeTest runs them on an empty PostgreSQL, then this branch's.
// The base is origin/main (-Psparta.upgrade.base=<ref> for another). Without that ref the test is skipped, unless
// -Psparta.upgrade.required=true (CI), which fails the build instead.
val upgradeBase = providers.gradleProperty("sparta.upgrade.base").orElse("origin/main")
val upgradeRequired = providers.gradleProperty("sparta.upgrade.required").map { it.toBoolean() }.orElse(false)
val mainMigrations = layout.buildDirectory.dir("upgrade/main")
val repoRoot = rootProject.projectDir
val serviceDir = project.projectDir.relativeTo(rootProject.projectDir).invariantSeparatorsPath

val extractMainMigrations = tasks.register("extractMainMigrations") {
    description = "Extracts main's migrations from git for the migration upgrade test."
    group = "verification"
    outputs.dir(mainMigrations)
    outputs.upToDateWhen { false }   // main moves; always read it again (it is small)
    val base = upgradeBase
    val required = upgradeRequired
    val target = mainMigrations
    doLast {
        val dir = target.get().asFile
        dir.deleteRecursively()
        val zip = File(dir.parentFile, "main.zip")
        dir.parentFile.mkdirs()
        fun git(vararg args: String): Pair<Int, String> {
            val process = ProcessBuilder("git", *args).directory(repoRoot).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            return process.waitFor() to output.trim()
        }
        val (found, refOutput) = git("rev-parse", "--verify", "--quiet", "${base.get()}^{commit}")
        if (found != 0) {
            val message = "No migrations of ${base.get()} to upgrade from: the ref is missing $refOutput".trim()
            if (required.get()) throw GradleException(message)
            logger.warn("$message. The migration upgrade test is skipped.")
            return@doLast
        }
        // One archive per folder: git fails a pathspec that matches nothing, which here only means main has no
        // migrations there yet (a new service, or one without a database such as the gateway): nothing to extract.
        dir.mkdirs()
        for (pathspec in listOf(":(glob)libs/*/src/main/resources/db/**", ":(glob)$serviceDir/src/main/resources/db/**")) {
            val (code, output) = git("archive", "--format=zip", "-o", zip.absolutePath, base.get(), "--", pathspec)
            if (code != 0) {
                if (output.contains("did not match any files")) continue
                throw GradleException("Could not read the migrations of ${base.get()} ($pathspec): $output")
            }
            extractZip(zip, dir)
        }
        zip.delete()
    }
}

fun extractZip(zip: File, dir: File) {
    ZipFile(zip).use { archive ->
        archive.entries().asSequence().filter { !it.isDirectory }.forEach { entry ->
            val out = File(dir, entry.name)
            require(out.canonicalPath.startsWith(dir.canonicalPath)) { "Bad path in archive: ${entry.name}" }
            out.parentFile.mkdirs()
            archive.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
    }
}

tasks.named("test", Test::class.java) {
    dependsOn(extractMainMigrations)
    systemProperty("sparta.upgrade.main-dir", mainMigrations.get().asFile.absolutePath)
}

// ── API and access-test coverage (PLT-09, NFR-MA-10) ──────────────────────────────────────────────────────────
// deploy/ci/test-coverage.py: every operation the service's done specs list has an @ApiTest, and protected ones
// their @AccessTest. Needs Python 3 with PyYAML. In GitHub Actions the report also goes to the job summary.
val testCoverage = tasks.register("testCoverage", Exec::class.java) {
    description = "Checks @ApiTest / @AccessTest against the operations of the service's done specs."
    group = "verification"
    val python = if (System.getProperty("os.name").lowercase().startsWith("windows")) "python" else "python3"
    workingDir = repoRoot
    commandLine(python, "deploy/ci/test-coverage.py", project.name)
    providers.environmentVariable("GITHUB_STEP_SUMMARY").orNull?.let { args("--summary", it) }
}

tasks.named("check") { dependsOn(testCoverage) }
