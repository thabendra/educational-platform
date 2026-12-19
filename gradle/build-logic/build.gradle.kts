plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.spring.boot.gradle.plugin)
    implementation(libs.spring.dependency.management.plugin)
    implementation(libs.sonarqube.gradle.plugin)    // sparta.sonar (PLT-09)
    implementation(libs.snakeyaml)          // generateErrorCodes reads contracts/errors/error-catalogue.yaml

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
