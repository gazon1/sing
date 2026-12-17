plugins {
    // The versions are pinned to the ones the repository itself builds with, so
    // the spike resolves from the same Gradle cache and adds no new toolchain.
    // AGP 9 ships Kotlin support itself — the separate `org.jetbrains.kotlin.android`
    // plugin is rejected by AGP 9.0 and later.
    id("com.android.application") version "9.5.1"
}

android {
    namespace = "com.singularity.todo.spike.mlkitdecision"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.singularity.todo.spike.mlkitdecision"
        // The ML Kit GenAI AAR declares minSdkVersion 26 — the same floor the
        // application itself uses.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "spike"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // The artifact under evaluation. Exact coordinate as published:
    // com.google.mlkit:genai-decision:1.0.0-alpha1 (alpha, minSdk 26).
    implementation("com.google.mlkit:genai-decision:1.0.0-alpha1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
