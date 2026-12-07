// The JAVA-ONLY fixture of the source roots collector.
//
// A module whose Kotlin model does NOT have a Java source set: the Java
// plugin is applied next to the Kotlin Multiplatform plugin, and the Java
// source set `integrationTest` belongs to the Java plugin alone. The Kotlin
// extension knows nothing about it — and the collector, which reads the
// Kotlin model, would not name it either.
//
// That is the case the collector must REFUSE: a source set that holds
// sources and that the model does not name is a hole in the inventory, and a
// hole in the inventory is a SMALLER selection — the selector stops seeing
// the code — and not a red build. The build with this module in it is a
// build that is supposed to FAIL.
//
// Why a MULTIPLATFORM module and not a JVM one: the Kotlin JVM plugin
// MIRRORS the source sets of the Java plugin into its own model — a Java
// source set of a JVM module becomes a Kotlin compilation, and a compilation
// whose role nobody wrote down is refused by name already. The case the
// collector cannot see is the one where the mirror does not happen, and the
// fixture is that case.
//
// The module is behind a flag (see settings.gradle.kts): the free
// configuration of the build does not carry it.
//
// The Java source of this module lives in a directory the checkout IGNORES
// (see .gitignore): the SCIP indexer the architecture gate runs dies with a
// ConcurrentModificationException on any .java file in the tree. The file
// is tracked all the same — `git add -f` takes it, a plain `git add` refuses
// it.

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("java")
}

kotlin {
    jvm()
}

// A Java source set the Kotlin model does not have. It holds a source, so
// the collector has to say that it cannot map it instead of skipping it.
java {
    sourceSets.register("integrationTest") {
        java.srcDir("src/integrationTest/java")
    }
}
