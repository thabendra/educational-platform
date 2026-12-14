// Shared Java setup for every SPARTA module (libraries and services):
// Java 25 toolchain, Spring Boot BOM, warnings are errors, JUnit 5.
// Versions come only from gradle/libs.versions.toml.

plugins {
    java
}

val libs = the<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = libs.findLibrary(alias).orElseThrow { GradleException("No library '$alias' in libs.versions.toml") }

group = "com.sparta"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.findVersion("java").get().requiredVersion)
    }
}

dependencies {
    for (bom in listOf("spring-boot-dependencies", "spring-grpc-dependencies", "spring-cloud-aws-dependencies")) {
        val platform = platform(lib(bom))
        implementation(platform)
        annotationProcessor(platform)
        testImplementation(platform)
        testAnnotationProcessor(platform)
    }
    testImplementation(lib("spring-boot-starter-test"))
    testRuntimeOnly(lib("junit-platform-launcher"))

    // Security floors for libraries that come in through other libraries (Trivy, PLT-01 AC-10).
    constraints {
        implementation(lib("guava")) { because("CVE-2026-102554 in 33.4.8") }
    }
}

plugins.withId("java-test-fixtures") {
    dependencies {
        for (bom in listOf("spring-boot-dependencies", "spring-grpc-dependencies", "spring-cloud-aws-dependencies")) {
            add("testFixturesImplementation", platform(lib(bom)))
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-processing,-serial", "-Werror"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("user.timezone", "UTC")
}
