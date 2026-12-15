// Tests of the local PostgreSQL bootstrap (PLT-02): init.sh and deploy/sql/bootstrap-databases.sql
// run in the real postgres image; AC-3 to AC-5 are checked with each user's own login.
plugins {
    id("sparta.java-conventions")
}

description = "SPARTA local PostgreSQL bootstrap tests"

dependencies {
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}

tasks.test {
    // The tests use the real files: the pinned image from versions.env, init.sh and the shared SQL.
    val localDir = layout.projectDirectory.dir("..")
    val sqlDir = rootProject.layout.projectDirectory.dir("deploy/sql")
    inputs.files(localDir.file("versions.env"), layout.projectDirectory.file("init.sh"), sqlDir.file("bootstrap-databases.sql"))
    systemProperty("sparta.local.dir", localDir.asFile.absolutePath)
    systemProperty("sparta.sql.dir", sqlDir.asFile.absolutePath)
}
