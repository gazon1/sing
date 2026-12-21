import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * `:sync-ingress` — the binary sync ingress (#3756, #3757).
 *
 * The server side of the Protobuf transport. It decodes the contract's bytes,
 * turns them into the SAME JSON arguments the JSON transport sends, and calls
 * the SAME Postgres functions the JSON transport calls. The merge, the
 * idempotency cache and the row-level policies are the database's, and this
 * service does not have a copy of any of them.
 *
 * ## What it is NOT
 *
 * It is not a second sync engine, and it is not a second implementation of
 * the merge. It is a codec with a door: bytes in, bytes out, and the caller's
 * own credentials passed through untouched.
 *
 * ## Why it depends on `:shared`
 *
 * Because the arguments it sends have to be the arguments the JSON transport
 * sends, byte for byte. The builder that makes them lives in
 * `core.sync.SyncRpcPayload`, and the mapping between the contract and the
 * protocol model lives in `core.sync.binary`. A second builder here would be
 * a second answer to "what does the server read", and the two would drift.
 */
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.detekt)
    application
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

application {
    mainClass.set("com.singularity.todo.sync.ingress.MainKt")
}

dependencies {
    // The protocol model, the shared payload builders and the contract's
    // mapping. See the note above: this edge is the reason the two transports
    // cannot disagree.
    implementation(project(":shared"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit.jupiter)
    // The harness that lets the routes be driven without a socket.
    testImplementation(libs.ktor.server.test.host)

    detektPlugins(project(":detekt-rules"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass — the same rule
    // every other module carries.
    failOnNoDiscoveredTests = true
}
