// The dependency-usage gate: what the project declares against what it uses.
//
// The gate answers a question the version catalog cannot. A Gradle coordinate
// does not determine an import package: `org.jetbrains.compose.material3:material3`
// is imported as `androidx.compose.material3` and `io.insert-koin:koin-core`
// as `org.koin.core`. So "does the module string appear in an import" is not
// a prefix test, and a first-two-segment heuristic over the catalog reports 45
// unused libraries on this tree — every one of them used.
//
// The answer needs the artifacts each configuration resolved and the packages
// inside them. Gradle knows the first part; the second is read from the
// archives.
//
// WHY A MODULE AND NOT A SOURCE SET
//
// The analysis is a tool and not a library: it reads the tree, it is not
// published, and `:shared` must not carry it into the app artifact. It holds
// the one Kotlin lexer as well — the gate reads sources and has to know where a
// comment ends — and `:shared`'s architecture tests reach it from here, which
// is why the lexer is public.
//
// THE RESOLUTION IS GRADLE'S
//
// `:shared:exportDependencyUsageResolution` resolves the source sets with the
// Dependency Resolution API and writes what it resolved; this module compares
// that with what the sources import.

plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass.
    failOnNoDiscoveredTests = true
    // The shared fixture table lives at the root of the worktree, and the test
    // that reads it has to know where that is.
    systemProperty("repoRoot", rootProject.projectDir.absolutePath)
}

// The manifest `:shared` writes: what each source set resolved, and from
// which coordinate.
val dependencyUsageManifest =
    rootProject.layout.buildDirectory.file("diagnostics/dependency-usage/resolved.tsv")

// verifyDependencyUsage — the gate.
//
// Gradle resolves, this module compares. The comparison is a separate program
// because it must not end up on the classpath of the app: it is the tool, and
// the tool is not shipped.
tasks.register<JavaExec>("verifyDependencyUsage") {
    group = "verification"
    description = "Fails on a declared dependency that nothing imports."
    dependsOn(":shared:exportDependencyUsageResolution")
    mainClass.set("com.singularity.todo.dependencyusage.MainKt")
    classpath = sourceSets.main.get().runtimeClasspath
    args("--resolved", dependencyUsageManifest.get().asFile.absolutePath)
    args("--root", rootProject.projectDir.absolutePath)
}
