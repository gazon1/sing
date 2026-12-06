// The CONTRADICTORY fixture of the source roots collector.
//
// A module whose source sets are classified as production code AND as test
// code: the custom compilation `ambiguous` is declared a PRODUCTION one, and
// the TEST source set depends on the source set of that compilation — so the
// test compilation compiles it too. The source set is then in the production
// compilation (through `ambiguous`) and in the test one (through `test`), and
// a source set cannot be both.
//
// The build with this module in it is a build that is supposed to FAIL: a
// collector that silently prefers production turns an ambiguity into a
// decision, and the inventory then maps code the build does not ship.
//
// The module is behind a flag (see settings.gradle.kts), and the flag is a
// different value on purpose.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm {
        val test = compilations.getByName("test")
        val ambiguous = compilations.maybeCreate("ambiguous")
        // The source set of the custom compilation — `src/jvmAmbiguous`.
        ambiguous.defaultSourceSet
        // The test source set DEPENDS on it: the test compilation compiles it
        // as well, and the source set is in two classifications at once.
        test.defaultSourceSet.dependsOn(ambiguous.defaultSourceSet)
    }
}
