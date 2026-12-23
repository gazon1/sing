// The ANDROID fixture of the source roots collector.
//
// An Android module with flavors and build types, because those are the
// source sets AGP compiles a VARIANT from - the base one, the build type
// ones, the flavor ones and the variant ones - and the question the
// collector has to answer for each of them is the same: is this production
// code, or is it test code?
//
// The module is behind a flag (see settings.gradle.kts): the free
// configuration of the build does not carry it.

plugins {
    // No version: the plugin arrives on the buildscript classpath from the
    // root build script, which pins it through the version catalog.
    id("com.android.application")
}

android {
    namespace = "com.singularity.todo.fixtures.sourceroots.android"
    compileSdk =
        libs.versions.sdk.compile.major
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.singularity.todo.fixtures.sourceroots.android"
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()
    }

    // ONE flavor dimension, and the flavors are called free and paid - so
    // the source sets are `free` and `paid`, and the variant ones are
    // `freeDebug` and so on. A second dimension would prefix the flavor
    // source sets with the dimension name (`tierFree`), and the fixture
    // would be about a naming convention instead of about the rule.
    flavorDimensions += "tier"
    productFlavors {
        create("free")
        create("paid")
    }

    buildTypes {
        // A build type whose source set holds NO code: the build declares it
        // and the checkout does not have it. A declared source set that holds
        // no code needs no root - and the judge says so out loud instead of
        // passing over it in silence.
        create("qa")
    }

    // A GENERATED source directory: a directory under the build directory is
    // not a source a developer writes, so it is not a root the inventory can
    // name. The rule is about the PATH, so it holds whether the directory is
    // there yet or not.
    sourceSets
        .getByName("main")
        .java
        .directories
        .add("build/generated/source-roots-fixture")
}
