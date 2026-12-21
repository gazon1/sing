// The analysis behind the "read but never written" check, and nothing else yet.
//
// The decision logic ([UnwrittenPropertyAnalysis]) has no dependency on KSP or on the
// Kotlin compiler, so all of it is covered by plain JUnit tests that run in
// milliseconds. That separation is the point: the false positives live in the rules,
// not in the symbol plumbing, and this way they are tested without a compiler.
//
// NOT wired into the main build. See
// docs/decisions/2026-10-07-reading-a-state-property-is-not-writing-one.md — the KSP
// adapter is unwritten because KSP 2.3.11's `symbol-processing-api` artifact ships
// declarations only, and the expression API a reference walk needs is a separate
// artifact this repository does not yet depend on.

plugins {
    kotlin("jvm")
}

kotlin {
    // 21, not 17 (ADR 2026-12-17-the-build-needs-one-jdk-not-a-portal-plugin).
    // The whole build asks for one JDK, and 21 is the one that needs no
    // portal: the daemon JVM criteria provision it, and CI installs it.
    jvmToolchain(21)
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Discovering nothing is a configuration error, not a pass — see
    // `shared/build.gradle.kts`. This module's test class carries no tag and
    // this task applies no tag filter, so it is always discovered.
    failOnNoDiscoveredTests = true
}
