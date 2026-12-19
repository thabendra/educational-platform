// SonarQube analysis (PLT-09, NFR-MA-11, decision A-33). Applied by sparta.java-service (project key
// sparta-<service>) and by libs/build.gradle.kts (one project sparta-libs, each library a module).
// CI runs it against a temporary server: deploy/ci/sonar-gate.sh. Locally (optional), with a server on :9000:
//   SONAR_HOST_URL=http://localhost:9000 SONAR_TOKEN=<token> ./gradlew :services:hello:sonar
// The task does not compile: run it after check (it reads build/classes and the JaCoCo XML report).

plugins {
    id("org.sonarqube")
}

sonar {
    properties {
        property("sonar.projectKey", "sparta-${project.name.removePrefix("_")}")
        property("sonar.projectName", "SPARTA ${project.name.removePrefix("_")}")
        // Code generated into build/generated (error codes, gRPC stubs) is not ours to fix.
        property("sonar.exclusions", "**/build/generated/**")
        // The same classes the JaCoCo gate leaves out (sparta.java-conventions).
        property("sonar.coverage.exclusions",
            "**/*Application.java,**/*Configuration.java,**/*Properties.java,**/config/**,**/dto/**")
        // CI checks out one commit only; blame data would need the whole history.
        property("sonar.scm.disabled", "true")
    }
}
