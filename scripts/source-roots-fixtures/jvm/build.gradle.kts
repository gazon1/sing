// The JAVA/KOTLIN fixture of the source roots collector.
//
// A JVM module, because its source sets hold BOTH a Java directory and a
// Kotlin one: `src/main/java` and `src/main/kotlin` are two roots of the
// SAME source set, and both of them are production roots - while the two
// directories of the test source set are not.
//
// The module is behind a flag (see settings.gradle.kts): the free
// configuration of the build does not carry it.
//
// The Java sources of this module live in directories the checkout IGNORES
// (see .gitignore): the SCIP indexer the architecture gate runs dies with a
// ConcurrentModificationException on any .java file in the tree. The files
// are tracked all the same — `git add -f` takes them, a plain `git add`
// refuses them.

plugins {
    alias(libs.plugins.kotlinJvm)
}

// A Java directory the build adds BY HAND. The Java plugin is the source of
// truth for the Java directories of a module, and the model has to carry
// them: a Java directory that is not in the model is a production root the
// inventory does not cover.
java {
    sourceSets.named("main") {
        java.srcDir("src/main/java-extra")
    }
}
