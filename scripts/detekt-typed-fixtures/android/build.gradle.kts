// The ANDROID fixture of the typed detekt wiring.
//
// An Android application, because that is the shape whose tasks are named
// after the VARIANT and not after the compilation: `detektDebug`,
// `detektRelease`, `detektDebugUnitTest`, `detektDebugAndroidTest`. And
// because the sources of a variant do NOT come from the Kotlin model — an
// Android module has no Kotlin source sets — but from the variant itself, so
// the coverage of an Android compilation is read from there.
//
// The module is behind a flag (see settings.gradle.kts): the free build does
// not carry it.

plugins {
    // No version: the plugin arrives on the buildscript classpath from the
    // root build script, which pins it through the version catalog.
    id("com.android.application")
    alias(libs.plugins.detekt)
}

android {
    namespace = "com.singularity.todo.fixtures.detekttyped.android"
    compileSdk =
        libs.versions.sdk.compile.major
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.singularity.todo.fixtures.detekttyped.android"
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()
    }
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
}
