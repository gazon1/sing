pluginManagement {
    repositories {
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
        maven {
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

// Task outputs belong to this checkout, even when this build is loaded as a
// plugin build through `pluginManagement`. Plugin builds configured that way do
// NOT inherit the top-level build's `buildCache` block (they are configured
// before the main build's settings are evaluated), so the cache directory is
// pinned here to the same worktree-local catalog as the root build.
// See docs/decisions/2026-12-19-gradle-owns-full-tree-ktlint.md and the
// worktree-local build-cache invariant (#3724).
buildCache {
    local {
        directory = File(rootDir.parentFile, "build-cache")
    }
}

rootProject.name = "sing-build-logic"
