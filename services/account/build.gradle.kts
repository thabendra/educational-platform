// The Account service (ACC specs): accounts, sign-up, login, sessions and the token signing keys. Made from
// services/_template (PLT-01). See README.md.
plugins {
    id("sparta.java-service")
}

description = "SPARTA account service"

dependencies {
    implementation(project(":libs:platform-starter"))
    implementation(project(":libs:platform-web"))       // the API conventions (CON-04)
    implementation(project(":libs:platform-outbox"))    // account.* events in the same transaction (ACC-04, PLT-04)
    implementation(project(":libs:platform-jobs"))      // the retention purges (ACC-23, PLT-07)
    implementation(project(":libs:contracts-grpc"))     // the services Account serves: AccountSyncService (ACC-04)
    implementation(project(":libs:platform-grpc-client")) // the calls it makes, with their policies: Video (ACC-07)
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.boot.starter.data.redis) // Account Redis: pending sign-ups and codes (ACC-03)
    implementation(libs.flyway.postgresql)
    implementation(libs.nimbus.jose.jwt)                // signs access tokens, reads and publishes the JWKs (ACC-01)
    implementation(libs.spring.cloud.aws.starter.ses)   // the code email (ACC-03); LocalStack on kind
    implementation(libs.resilience4j.circuitbreaker)    //   and its circuit breaker
    implementation(libs.spring.security.crypto)         // Argon2id password hashes (ACC-03): the encoder only,
    runtimeOnly(libs.bcprov)                            //   not Spring Security's web filters; BouncyCastle computes it
    compileOnly(libs.lombok)                            // getters made while compiling; not in the image
    annotationProcessor(libs.lombok)
    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.localstack)  // SES
    testImplementation(libs.rest.assured)
    testImplementation(testFixtures(project(":libs:platform-starter")))
    testImplementation(testFixtures(project(":libs:platform-jobs")))   // PurgeChecks (ACC-23)
    testImplementation(libs.json.schema.validator)      // replies checked against the contract's schemas
    testImplementation(project(":libs:contracts-test"))  // EventContract: account.* events against events.yaml
}

// Contract tests read contracts/openapi/*.yaml; one key set test runs scripts/ops/jwt-keys.py (Python 3, openssl).
tasks.named<Test>("test") {
    systemProperty("sparta.contracts.dir", rootProject.layout.projectDirectory.dir("contracts").asFile.absolutePath)
    systemProperty("sparta.repo.dir", rootProject.layout.projectDirectory.asFile.absolutePath)
}
