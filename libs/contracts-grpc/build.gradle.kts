// libs/contracts-grpc (CON-02): the Java of contracts/proto, generated on every build and never edited or committed.
// The jar also carries client-policies.yaml and the protos' descriptor set (sparta/contracts/).
// Per proto file the message classes and per service its *Grpc class (the *ImplBase servers extend, and the blocking,
// future and async stubs callers use), in com.sparta.contracts.<service>.v1. A service, platform-grpc-client and
// contracts-test depend on this library, so callers and servers always use the same code from the same protos.
import com.google.protobuf.gradle.id
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    id("sparta.java-library")
    alias(libs.plugins.protobuf)
}

description = "SPARTA gRPC contracts"

dependencies {
    api(libs.protobuf.java)     // the messages' runtime (version from the Spring gRPC BOM)
    api(libs.grpc.protobuf)     // the marshallers of the generated stubs
    api(libs.grpc.stub)         // the stub and ImplBase classes they extend

    testImplementation(libs.grpc.inprocess)   // a real call, in memory
}

// The protos are read where they are (only *.proto files, so buf.yaml and client-policies.yaml next to them are not):
// a change regenerates, an unchanged build is up to date. google/protobuf/*.proto come with protoc.
val protoDir = rootProject.layout.projectDirectory.dir("contracts/proto")
sourceSets.main {
    proto {
        srcDir(protoDir)
    }
}

// group:name:version of a catalog library, as the protobuf plugin wants its artifacts.
fun coordinates(library: Provider<MinimalExternalModuleDependency>): String =
    library.get().let { "${it.module}:${it.versionConstraint.requiredVersion}" }

val protocArtifact = coordinates(libs.protoc.asProvider())
val grpcGeneratorArtifact = coordinates(libs.protoc.gen.grpc.java)

protobuf {
    protoc {
        artifact = protocArtifact
    }
    plugins {
        id("grpc") {
            artifact = grpcGeneratorArtifact
        }
    }
    generateProtoTasks {
        all().configureEach {
            // Every service and method of the protos in one file (descriptor_set.desc in the task's output folder),
            // so platform-grpc-client checks each policy names a real method without a list kept by hand.
            generateDescriptorSet = true
            descriptorSetOptions.includeImports = false
            plugins {
                id("grpc") {
                    option("@generated=omit")   // no javax.annotation.Generated, so no javax.annotation library
                }
            }
        }
    }
}

// The jar carries the call policies and the descriptor set at sparta/contracts/, where platform-grpc-client's
// ClientPolicies reads them: a service runs from jars, so the contract travels with the code generated from it.
val generateProto = tasks.named<com.google.protobuf.gradle.GenerateProtoTask>("generateProto")
tasks.named<ProcessResources>("processResources") {
    from(protoDir.file("client-policies.yaml")) { into("sparta/contracts") }
    from(generateProto.map { it.descriptorPath }) { into("sparta/contracts") }
    dependsOn(generateProto)
}

// Every Java file of main is generated: protoc's code is not ours to change, so its warnings don't fail the build
// here (they are still printed). The tests keep -Werror.
tasks.named<JavaCompile>("compileJava") {
    options.compilerArgs.remove("-Werror")
}

// The generators must equal the runtime the Spring gRPC BOM brings, or the generated code can fail at run time
// (protobuf checks its generated code's version when a class loads). A BOM update that moves the runtime fails
// here until protoc and grpc-java in gradle/libs.versions.toml are moved with it.
val checkGeneratorVersions = tasks.register("checkGeneratorVersions") {
    description = "Fails when protoc or protoc-gen-grpc-java differ from the protobuf-java and grpc-java at runtime."
    group = "verification"
    val wanted = mapOf(
        "com.google.protobuf:protobuf-java" to libs.versions.protoc.get(),
        "io.grpc:grpc-api" to libs.versions.grpc.java.get(),
    )
    val resolved = configurations.named("runtimeClasspath").map { classpath ->
        classpath.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
            .associate { "${it.group}:${it.module}" to it.version }
    }
    inputs.property("wanted", wanted)
    inputs.property("resolved", resolved)
    doLast {
        val runtime = resolved.get()
        val problems = wanted.mapNotNull { (module, generator) ->
            val version = runtime[module]
            if (version == generator) null
            else "$module is ${version ?: "missing"} at runtime, but its generator is pinned to $generator"
        }
        if (problems.isNotEmpty()) {
            throw GradleException(problems.joinToString("\n", postfix = "\nMove protoc / grpc-java in gradle/libs.versions.toml to the runtime's version."))
        }
    }
}
tasks.named("check") { dependsOn(checkGeneratorVersions) }

// The completeness test counts the rpc lines of the .proto files itself.
tasks.test {
    inputs.dir(protoDir)
    systemProperty("sparta.proto-dir", protoDir.asFile.absolutePath)
}
