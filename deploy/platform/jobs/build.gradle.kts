// Tests of the db-bootstrap Job (PLT-11 AC-9): db-bootstrap.sh and deploy/sql/bootstrap-databases.sql run twice in
// the Job's image against two PostgreSQL containers standing in for the RDS instances core and social.
plugins {
    id("sparta.java-conventions")
}

description = "SPARTA db-bootstrap Job tests"

dependencies {
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.postgresql)
}

tasks.test {
    // The tests use the real files: the pinned image from versions.env, the Job's script and the shared SQL.
    val jobDir = layout.projectDirectory
    val localDir = rootProject.layout.projectDirectory.dir("deploy/local")
    val sqlDir = rootProject.layout.projectDirectory.dir("deploy/sql")
    inputs.files(localDir.file("versions.env"), jobDir.file("db-bootstrap.sh"), sqlDir.file("bootstrap-databases.sql"))
    systemProperty("sparta.job.dir", jobDir.asFile.absolutePath)
    systemProperty("sparta.local.dir", localDir.asFile.absolutePath)
    systemProperty("sparta.sql.dir", sqlDir.asFile.absolutePath)
}
