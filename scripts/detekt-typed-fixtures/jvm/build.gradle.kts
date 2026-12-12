// The JVM fixture of the typed detekt wiring.
//
// A plain JVM module, because that is the shape the detekt plugin registers
// one type-resolution task per COMPILATION for: `detektMain` and `detektTest`,
// with no target in the name.
//
// The module is behind a flag (see settings.gradle.kts): the free build does
// not carry it.

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.detekt)
}

// A SECOND source root of the production source set.
//
// The coverage compares the roots the Kotlin model names with the sources the
// detekt task reads, so the fixture needs more than one root: with one root,
// a task that reads nothing at all says the same thing as a task that reads
// all of it.
kotlin {
    sourceSets.named("main") {
        kotlin.srcDir("src/main/extra/kotlin")
    }
}

// The MODE that hides the second root from the analysis — the case the
// coverage has to catch. The typed task is given a NARROWER source than the
// compilation has, exactly as a plugin that stopped reading a source set
// would, and the coverage has to say which root is not read.
//
// The mode is the flag that put the fixtures into the build.
val fixtureMode: String = providers.gradleProperty("detektTypedFixtures").getOrElse("")
if (fixtureMode == "uncovered") {
    tasks.named<dev.detekt.gradle.Detekt>("detektMain") {
        setSource(file("src/main/kotlin"))
    }
}

detekt {
    // The config of the fixture, not the one of the repository: the repo's
    // config holds the custom rule sets of :detekt-rules, and the fixture
    // does not apply that plugin.
    config.setFrom(file("detekt.yml"))
    buildUponDefaultConfig = true
}
