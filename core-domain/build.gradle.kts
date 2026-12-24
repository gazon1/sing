import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.detekt)
}

kotlin {
    jvmToolchain(21)

    jvm {
        compilerOptions {
        }
    }

    android {
        namespace = "com.singularity.todo.coredomain"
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
            freeCompilerArgs.add("-Xopt-in=kotlin.time.ExperimentalTime")
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.collections.immutable)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
        }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass. The same rule
    // the other modules carry — see `shared/build.gradle.kts` for the incident
    // it comes from. This module's single test class is `@Tag("fast")` and
    // this task applies no tag filter, so it always discovers it.
    failOnNoDiscoveredTests = true
}

// detekt — same rules as every other module. The moved domain models were in
// `:shared`; its baseline is keyed by file name, so sharing it keeps the
// repository's accepted debt suppressed after the move instead of reporting it
// again as new.
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/baseline-shared.xml")
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/commonMain/kotlin", "src/commonTest/kotlin")
}

dependencies {
    detektPlugins(project(":detekt-rules"))
}
