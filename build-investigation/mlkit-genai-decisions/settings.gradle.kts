// A STANDALONE Gradle build: this directory is not included by the repository's
// root `settings.gradle.kts`, so `:androidApp`, `:shared` and every other module
// are untouched by it. The spike owns its own dependency graph — that is what
// "no production dependency" means here: the ML Kit GenAI artifact never
// reaches the app's classpath.
//
// Build it with the repository's own wrapper (see README.md):
//   ./gradlew -p build-investigation/mlkit-genai-decisions :app:assembleDebug

pluginManagement {
    repositories {
        google()
        // Maven Central through Google's official mirror — the same mirror the
        // root build uses, for the same reason (see the root settings script).
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "mlkit-decision-spike"

include(":app")
