import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * `:spike:protobuf` — the toolchain spike for the Protobuf contract (#3753).
 *
 * A spike is a measurement, and a measurement that nobody can repeat is an
 * anecdote. This module is the repeatable half of #3753: it takes a tiny
 * schema, generates Kotlin from it with Square Wire, and compiles that Kotlin
 * for the two targets the product ships — Android and JVM Desktop — inside the
 * repository's own build, with the repository's own Kotlin, AGP and Gradle.
 *
 * The schema in `src/commonMain/proto` is NOT the sync contract. The contract
 * is #3755's work; this schema carries only the four properties the transport
 * needs (a 64-bit LSN, field presence, a oneof and an unknown field) so that
 * the generator's behaviour on them can be demonstrated rather than assumed.
 *
 * The decision this module backs is written down in
 * `docs/architecture/protobuf-spike.md`.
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
        namespace = "com.singularity.todo.spike.protobuf"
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
            // The runtime the generated code compiles against. The Wire plugin
            // adds it too; naming it here says what the generated code needs,
            // and the version comes from the one place the build keeps versions.
            implementation(libs.wire.runtime)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            // The generated types speak Okio's `ByteString`, and the test needs
            // it to write the bytes of an unknown field by hand.
            implementation(libs.okio)
        }
    }
}

wire {
    // The schema lives in the module's own common source set, so the generated
    // Kotlin and the schema sit next to each other in the tree — and the path
    // of the schema is the path of the contract it grows into.
    sourcePath("src/commonMain/proto")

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
    // application policies, and a spike module is not application code.
    config.setFrom(rootProject.file("config/detekt/detekt-minimal.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/commonMain/kotlin", "src/commonTest/kotlin")
}
