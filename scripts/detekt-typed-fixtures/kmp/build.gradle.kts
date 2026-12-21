// The MULTIPLATFORM fixture of the typed detekt wiring.
//
// A multiplatform module, because the shape of its wiring is different from
// the JVM one: the detekt plugin names its tasks after the compilation AND the
// target (`detektMainJvm`), and the source sets of the compilations OVERLAP —
// `commonMain` belongs to the production compilation of every target, and
// `commonTest` to the test compilation of every target. A source set that
// belongs to more than one compilation is not a hole, and the coverage has to
// say so.
//
// The `dev` compilation is a custom one with NO source of its own: a
// compilation that compiles nothing is not a hole either, and the coverage has
// to allow it.
//
// The module is behind a flag (see settings.gradle.kts): the free build does
// not carry it.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.detekt)
}

kotlin {
    jvm {
        val main = compilations.getByName("main")
        val dev = compilations.maybeCreate("dev")
        dev.associateWith(main)
        // The source set of the compilation — `src/jvmDev` — is created when
        // the compilation asks for it, and the checkout does not have it: the
        // compilation compiles nothing, and that is allowed.
        dev.defaultSourceSet
    }
}

detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
}
