import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * `:sync-proto` — the Protobuf contract of the sync protocol (#3755).
 *
 * The module holds two things and nothing else:
 *
 *   1. the Kotlin the generator writes from `proto/sync/v1/sync.proto` — the
 *      schema the Buf workspace protects, which lives at the root of the
 *      repository because it is the contract every peer reads, not a source
 *      file of this module;
 *   2. the mapping between the contract's own value type and JSON, which is
 *      the one piece of the contract that has to know about the application's
 *      persistence format.
 *
 * What is NOT here is the application's own model. The contract is a wire
 * format, and a wire format that knows what a Task is has stopped being one:
 * the schema is the source of truth, and the models are mapped ONTO it, never
 * the other way round.
 *
 * The module is a leaf of the build graph on purpose. It depends on the Wire
 * runtime and on JSON, and on nothing of the application's — a contract that
 * pulled the application in would be a contract the application could not
 * escape from.
 */
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.kotlin.multiplatform.library")
    id("com.squareup.wire")
    alias(libs.plugins.detekt)
}

kotlin {
    jvmToolchain(21)

    jvm()

    android {
        namespace = "com.singularity.todo.sync.proto"
        compileSdk =
            libs.versions.sdk.compile.major
                .get()
                .toInt()
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()

        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }

        // The Android target runs the same tests on the JVM, with no emulator:
        // "it compiles for Android" is a weaker claim than "the generated code
        // behaves the same on Android".
        withHostTest {}
    }

    sourceSets {
        commonMain.dependencies {
            // The runtime the generated code compiles against.
            implementation(libs.wire.runtime)
            // The contract's value type is mapped onto JSON, and JSON is what
            // PostgreSQL stores the documents in.
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            // The generated types speak Okio's `ByteString`.
            implementation(libs.okio)
        }
    }
}

wire {
    // The schema lives at the root of the repository, in the Buf workspace's
    // module directory — ONE copy of the contract, protected by the Buf gate,
    // and not a second copy inside this module that could drift from it.
    sourcePath("../proto/sync")

    // The Kotlin generator, and only it: the Java generator would produce a
    // second set of types for the same schema, and nothing in this repository
    // is written in Java.
    kotlin {}
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass — the same rule
    // every other module carries.
    failOnNoDiscoveredTests = true
}

detekt {
    // The minimal configuration, not the application's: the custom rule sets are
    // application policies, and a contract module is not application code. The
    // generated sources are not analysed either — they are generated, they are
    // never hand-edited, and a rule about them is a rule about the generator.
    config.setFrom(rootProject.file("config/detekt/detekt-minimal.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/commonMain/kotlin", "src/commonTest/kotlin")
}
