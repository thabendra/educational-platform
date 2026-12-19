// SPARTA root build. `./gradlew check` also runs the tests of gradle/build-logic
// (for example the error-code generator of PLT-03), which is an included build.
plugins {
    base
}

tasks.named("check") {
    dependsOn(gradle.includedBuild("build-logic").task(":check"))
}

// What CI's "platform" job runs when shared code changes (PLT-09): the checks of build-logic, every library and
// the local-environment tests, but not the services (each service has its own pipeline).
tasks.register("platformCheck") {
    description = "Runs check for build-logic, libs/* and deploy/*, not for services."
    group = "verification"
    dependsOn(gradle.includedBuild("build-logic").task(":check"))
    // Only real modules: :deploy and :deploy:local are just folders on the way to :deploy:local:postgres.
    dependsOn(subprojects.filter {
        (it.path.startsWith(":libs:") || it.path.startsWith(":deploy:")) && it.buildFile.isFile
    }.map { "${it.path}:check" })
}

// Log inspection (PLT-08, NFR-SE-10, NFR-PR-07): no secret or personal data in any test's log output.
// Run after the tests: ./gradlew test agentTest logInspection. Rules and exceptions: deploy/ci/log-inspection.txt.
val logRules = layout.projectDirectory.file("deploy/ci/log-inspection.txt").asFile
val testResults = fileTree(layout.projectDirectory) {
    include("services/*/build/test-results/**/*.xml", "libs/*/build/test-results/**/*.xml")
}

tasks.register("logInspection") {
    description = "Fails when a test's log output holds a JWT, a bearer token, an email address or a test secret."
    group = "verification"
    inputs.file(logRules)
    inputs.files(testResults)
    // After every test task in the build, so it reads this run's results (a fresh CI runner has no others).
    // Live collections: the subprojects' Test tasks are registered after this root script runs.
    mustRunAfter(subprojects.map { it.tasks.withType(Test::class.java) })
    val rules = logRules
    val results = testResults
    doLast {
        val lines = rules.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        fun values(kind: String) = lines.filter { it.startsWith("$kind:") }.map { it.substringAfter(":").trim() }
        val secrets = values("secret")
        val allowed = values("allow")
        val skipped = values("skip").toSet()
        val patterns = mapOf(
            "JWT" to Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"),
            "bearer token" to Regex("(?i)bearer\\s+\\S+"),          // the same three patterns as the collector
            "email address" to Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        )
        val output = Regex("<system-(?:out|err)><!\\[CDATA\\[(.*?)]]></system-(?:out|err)>", RegexOption.DOT_MATCHES_ALL)
        val problems = mutableListOf<String>()
        var inspected = 0
        for (file in results.files.sorted()) {
            val xml = file.readText()
            val suite = Regex("<testsuite name=\"([^\"]+)\"").find(xml)?.groupValues?.get(1) ?: file.name
            if (suite in skipped) continue
            inspected++
            for (block in output.findAll(xml)) {
                for (line in block.groupValues[1].lines()) {
                    var text = line
                    allowed.forEach { text = text.replace(it, "") }
                    val found = patterns.filterValues { it.containsMatchIn(text) }.keys +
                        secrets.filter { text.contains(it) }.map { "test secret" }
                    if (found.isNotEmpty()) {
                        problems += "$suite: ${found.joinToString()} in: ${line.take(200)}"
                    }
                }
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException("Log inspection found ${problems.size} line(s) with secrets or personal data " +
                "(NFR-SE-10, NFR-PR-07):\n" + problems.take(50).joinToString("\n"))
        }
        // Nothing to read means the tests didn't run before it: never report that as clean (PLT-09).
        if (inspected == 0) {
            throw GradleException("Log inspection found no test results to read: run it with the tests, " +
                "e.g. ./gradlew check logInspection")
        }
        logger.lifecycle("Log inspection: $inspected test result files, no secrets or personal data.")
    }
}
