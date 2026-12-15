// SPARTA root build. `./gradlew check` also runs the tests of gradle/build-logic
// (for example the error-code generator of PLT-03), which is an included build.
plugins {
    base
}

tasks.named("check") {
    dependsOn(gradle.includedBuild("build-logic").task(":check"))
}
