// The libs/ folder as one SonarQube project, sparta-libs, with each library a module (PLT-09).
// Each library's own build is in libs/<name>/build.gradle.kts.
plugins {
    id("sparta.sonar")
}
