// The METADATA fixture of the source roots collector.
//
// A multiplatform module with NO platform target on purpose: only the
// METADATA target compiles its source sets. The metadata target must not
// classify a source set by itself - a shared source set is classified by the
// platform target that compiles it into production or into a test - so this
// module makes the build REFUSE itself, naming the source set nobody
// classified.
//
// The module is behind a flag (see settings.gradle.kts), and the flag is a
// different value on purpose: the build with this module in it is a build
// that is supposed to FAIL.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}
