// libs/platform-grpc-client (CON-02): how every service calls another over gRPC.
// ClientPolicies reads contracts/proto/client-policies.yaml from the contracts jar, checks it against the protos and
// merges each entry with the defaults; the client factory (GrpcClients) and the metadata interceptor build on it.
// A service adds this library and gets the GrpcClients bean (GrpcClientsAutoConfiguration): its name as caller,
// the sparta.grpc.* settings, one channel per target service (the Kubernetes Service, or sparta.grpc.targets.<x>).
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
    implementation(project(":libs:platform-core"))     // the errorCode of grpc.call_failed (GrpcErrorMapper)
    implementation(libs.slf4j.api)
    implementation(libs.spring.boot.autoconfigure)     // GrpcClientsAutoConfiguration: the bean of every service
    runtimeOnly(libs.grpc.netty)                       // the transport of the cluster channels

    testImplementation(project(":libs:contracts-test"))   // GrpcStub: the target, in memory
    testImplementation(libs.spring.boot.starter.test)     // ApplicationContextRunner, and Logback to read the log
}

// AC-8 compares the policies with the allowed calls of PLT-11, read where they are.
val allowedCalls = rootProject.layout.projectDirectory.file("deploy/platform/allowed-calls.yaml")
tasks.test {
    inputs.file(allowedCalls)
    systemProperty("sparta.allowed-calls", allowedCalls.asFile.absolutePath)
}
