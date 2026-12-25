// libs/platform-copy (PLT-06): read-only copies of another service's data (§8.3). A feature spec declares its copy
// table once (CopyTable); events and the resync job write it with a version-checked upsert, so only newer versions
// change a row. Later: Copies (the upsert), the resync job, the management endpoint and the lag metric.
plugins {
    id("sparta.java-library")
}

description = "SPARTA platform copy tables"
