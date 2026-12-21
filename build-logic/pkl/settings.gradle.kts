// The build of the Pkl codegen plugin.
//
// It is an INCLUDED build, and that is what makes the plugin usable by the
// main build without publishing anything anywhere: `pluginManagement` in the
// root settings includes this build, and the `plugins {}` block of a module
// then resolves the id from here. The alternative — a plugin project of the
// main build — cannot be applied by a module of the same build at all: the
// plugin classes would have to be on the buildscript classpath of a project
// that does not depend on them, and a buildscript classpath cannot carry a
// project dependency.
//
// The repositories are DECLARED here and not inherited: an included build has
// its own `pluginManagement`, and the mirror the CI runners need (the runners
// lost `repo.maven.apache.org` on 2026-11-18) is declared before Central for
// the same reason it is in the root settings — Gradle fetches an artifact
// from the repository that served its metadata.
pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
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
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
    // The version catalogue is the ROOT one. The plugin compiles against the
    // same Kotlin the application compiles with, and a second catalogue with
    // the same numbers in it is how a toolchain drifts: the root catalogue is
    // read from here, and there is one number per thing in the repository.
    versionCatalogs {
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "pkl"
