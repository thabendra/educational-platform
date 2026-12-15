// libs/platform-core (PLT-03): the shared base every service's data and errors build on.
// Ids (UUIDv7), BaseEntity and the common columns, optimistic-update helpers, SpartaException,
// the ErrorCode enum generated from contracts/errors/error-catalogue.yaml, the REST and gRPC
// error mappers, and the shared SQL in db/common. platform-starter depends on it.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform core"

dependencies {
    implementation(libs.uuid.creator)
}
