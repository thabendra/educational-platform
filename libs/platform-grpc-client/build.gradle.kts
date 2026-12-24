// libs/platform-grpc-client (CON-02): how every service calls another over gRPC.
// ClientPolicies reads contracts/proto/client-policies.yaml from the contracts jar, checks it against the protos and
// merges each entry with the defaults; the client factory (GrpcClients) and the metadata interceptor build on it.
plugins {
    id("sparta.java-library")
}

description = "SPARTA gRPC client"

dependencies {
    api(project(":libs:contracts-grpc"))   // the stubs, client-policies.yaml and the descriptor set
    implementation(libs.snakeyaml)
    implementation(libs.resilience4j.circuitbreaker)   // per target service: 5 in a row, open 30 s
    implementation(libs.resilience4j.bulkhead)         // per target service: 50 calls at once
    api(libs.micrometer.core)                          // GrpcClients takes a MeterRegistry (breaker state)

    testImplementation(project(":libs:contracts-test"))   // GrpcStub: the target, in memory
}

// AC-8 compares the policies with the allowed calls of PLT-11, read where they are.
val allowedCalls = rootProject.layout.projectDirectory.file("deploy/platform/allowed-calls.yaml")
tasks.test {
    inputs.file(allowedCalls)
    systemProperty("sparta.allowed-calls", allowedCalls.asFile.absolutePath)
}
