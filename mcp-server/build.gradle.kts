import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.detekt)
    // Koin Compiler Plugin — validates classic DSL at compile time for this entry point.
    // Without this, AiToolsModule's get<Logger>() dependency on coreLoggingModule() is
    // validated only at runtime (McpServerEndToEndTest failure, fixed in #254).
    id("io.insert-koin.compiler.plugin")
    application
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.add("-Xskip-metadata-version-check")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
}

/**
 * The version this server reports in the MCP handshake.
 *
 * Read from the same property as the desktop app rather than from a literal: the
 * handshake field is what a client shows when something behaves unexpectedly, and a
 * literal there is a version nobody can check against the checkout. Two version
 * properties is how a 0.2.1 package ended up reporting 0.1.0 forever.
 */
val appVersion = (project.findProperty("desktopAppVersion") as String?) ?: "0.1.0"

application {
    mainClass.set("com.singularity.todo.mcp.MainKt")
    // The same Gradle property the desktop launcher and the Android build use, so there
    // is one version source: the release pipeline sets `desktopAppVersion`, and a client
    // that connects to the MCP server is told the same version the desktop launcher
    // prints.
    applicationDefaultJvmArgs = listOf("-Dsingularity.version=$appVersion")
}

// `applicationDefaultJvmArgs` reaches the installed distribution's start scripts; the
// `run` task is a separate JavaExec and needs the same property.
tasks.named<JavaExec>("run") {
    jvmArgs("-Dsingularity.version=$appVersion")
}

// The screen-inspector host capability is a build-time decision: the host is compiled in
// only when the build passes `-Psingularity.inspector.host.enabled=true`. It is generated
// into the source set so the runtime gate never resolves a user-overridable JVM property.
//
// The property is not the release boundary by itself. "The release pipeline passes
// nothing" is a convention, and a convention is not an invariant: anything that can pass
// `-P` to the packaging task can produce a release artefact with a remote-control host
// compiled in. So the release path refuses the combination instead of relying on nobody
// passing it — see the `distZip`/`distTar`/`installDist` guard below.
val inspectorHostEnabled =
    providers
        .gradleProperty(
            "singularity.inspector.host.enabled",
        ).orElse("false")
        .get()
        .toBoolean()

val inspectorHostBuildDir = layout.buildDirectory.dir("generated/src/main/kotlin")

val generateInspectorHostBuildConfig =
    tasks.register("generateInspectorHostBuildConfig") {
        val generatedRoot = layout.buildDirectory.get().asFile
        val hostEnabled = inspectorHostEnabled
        // Declared so Gradle tracks this task as a real generation step: without an
        // output the task always runs, and without an input a changed property does not
        // invalidate it. The property is the input, the directory is the output.
        inputs.property("singularity.inspector.host.enabled", hostEnabled)
        outputs.dir(generatedRoot.resolve("generated/src/main/kotlin"))
        doLast {
            val dir = generatedRoot.resolve("generated/src/main/kotlin").resolve("com/singularity/todo/mcp")
            dir.mkdirs()
            dir.resolve("InspectorHostBuildConfig.kt").writeText(
                "package com.singularity.todo.mcp\n\n" +
                    "object InspectorHostBuildConfig {\n" +
                    "    const val INSPECTOR_HOST_ENABLED: Boolean = $hostEnabled\n" +
                    "}\n",
            )
        }
    }

sourceSets["main"].kotlin.srcDir(inspectorHostBuildDir.get().asFile)

tasks.named("compileKotlin") {
    dependsOn(generateInspectorHostBuildConfig)
}

/*
 * Compose Multiplatform reaches `savedstate-compose-desktop` by two routes on the
 * runtime classpath, and Gradle refuses to install a distribution that lists the
 * same jar twice. One copy is the right outcome — two paths to one artefact is not a
 * version conflict — so `installDist` never had a chance to work before this.
 */
distributions {
    main {
        contents {
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        }
    }
}

// A packaged distribution is what leaves the checkout: it is the artefact a user runs,
// so it is the release boundary. `compileKotlin` is deliberately not guarded — a
// developer who wants a host-enabled build still has `run`, `jar` and the test tasks.
// The refusal is a `doFirst` and not a configuration-time check: this must break the
// packaging task, not every task in a host-enabled checkout.
//
// Everything the closure needs is a plain `String`/`Boolean` captured at configuration
// time. A `doFirst` that touches a script-level `val` (a task reference, the project)
// makes the task unserializable for the configuration cache, and the failure lands in
// whichever build reuses the entry — not in this one.
listOf("distZip", "distTar", "installDist").forEach { name ->
    val releaseArtifact = ":mcp-server:$name"
    // A local, captured by the action below. `scripts/tests/test_inspector_release_boundary.py`
    // pins that the action reads this name rather than a build-script property.
    val hostInArtifacts = inspectorHostEnabled
    tasks.named(name) {
        doFirst {
            if (hostInArtifacts) {
                throw GradleException(
                    "$releaseArtifact is a release artefact, and the screen-inspector host is a " +
                        "development/test capability that must not be compiled into one. Build it " +
                        "without -Psingularity.inspector.host.enabled=true; use `run`, `jar` or a " +
                        "test task for a host-enabled build.",
                )
            }
        }
    }
}

dependencies {
    implementation(libs.kotlin.sdk)
    implementation(project(":shared"))
    implementation(libs.koog.agents)
    implementation(libs.koin.core)
    implementation(libs.kermit.koin)
    implementation(libs.androidx.room3.runtime)
    implementation(libs.androidx.sqlite)
    implementation(libs.androidx.datastore.preferences.core)
    compileOnly(libs.androidx.room3.compiler)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kermit)
    implementation(libs.kotlinx.io.core.jvm)
    implementation(libs.ktor.io.jvm)

    testImplementation(libs.jvm.test)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(kotlin("reflect"))
    // The e2e test reads the database the spawned server wrote, to see what a tool
    // call actually stored. The app opens SQLite through androidx.sqlite; a plain JDBC
    // reader needs the driver itself, and the project already ships it for desktopApp.
    testImplementation(libs.sqlite.jdbc)
    // Allure test reporting — generates JSON results for CI integration
    testImplementation(libs.allure.kotlin.junit5)
}

// ---------------------------------------------------------------------------
// detekt — the same configuration as every other module
// ---------------------------------------------------------------------------
//
// This module was on `detekt-minimal.yml` because it used to be a launcher that
// held no logic of its own. It does not any more — it is a thin launcher over the
// server in `:shared`, with one end-to-end test beside it — and a module on a
// reduced configuration is a module whose rules are a choice nobody made: the
// project's own rules, the ones written for this repository, did not reach it.
//
// So it is on the root configuration and on `:detekt-rules`, like every other
// module. Whatever that finds is fixed rather than baselined.
dependencies {
    detektPlugins(project(":detekt-rules")) // PassThroughUseCaseRule — flags thin wrappers in *UseCase.kt
}

// ── The memory budget ───────────────────────────────────────────────────────
//
// The heap of a test fork is a MEASUREMENT, and the measurement lives in
// `config/docs/gradle-memory-budget.properties` — the record, one file, read by
// the build. The tables and the failed measurements behind it are in
// `docs/decisions/2026-10-22-gradle-memory-budget.md`.
//
// This module reads its OWN line of the record, so the number its test JVMs
// run with is the number the record holds for this module.
// `scripts/check-memory-budget.py` is what keeps the two in step.
val memoryBudget =
    Properties().apply {
        rootProject.file("config/docs/gradle-memory-budget.properties").inputStream().use { load(it) }
    }
val testTaskHeap =
    memoryBudget.getProperty("test.heap.module.mcp-server")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no test.heap.module.mcp-server — " +
                "the heap of this module's test tasks has to be recorded somewhere.",
        )

// JUnit Platform (Jupiter) — enables @Tag, @Nested, @ParameterizedTest, @TempDir, @AutoClose
tasks.withType<Test>().configureEach {
    // The build capability the generated constant carries, handed to the test JVM.
    //
    // `InspectorHostBuildConfigTest` asserts that the constant matches this property in
    // *both* directions: a default build must generate `false`, and a build that passed
    // `-Psingularity.inspector.host.enabled=true` must generate `true`. A test that only
    // asserted `false` would fail the explicitly supported host-enabled development build
    // — the configuration this module is meant to be exercised in.
    systemProperty("singularity.inspector.host.enabled", inspectorHostEnabled.toString())
    useJUnitPlatform {
        // Jupiter parallel execution — see Phase 5 plan note in shared/build.gradle.kts.
        systemProperty("junit.jupiter.execution.parallel.enabled", "true")
        systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
        systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
        systemProperty("junit.jupiter.execution.parallel.config.strategy", "dynamic")

        val tags =
            (project.findProperty("test.tags") as String?)
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() } ?: emptyList()
        when {
            tags.isEmpty() -> {
                // Default: run everything EXCEPT @Tag("slow") — slow requires -Ptest.tags=slow
                excludeTags("slow")
            }

            // `-Ptest.tags=all` applies no tag filter at all. JUnit's
            // includeTags() excludes untagged tests, so passing a tag list runs
            // only the tagged minority. See the deferred-backlog entry
            // `include-tags-excludes-untagged-tests`.
            tags == listOf("all") -> {
                Unit
            }

            else -> {
                includeTags(*tags.toTypedArray())
            }
        }
    }
    // No `failOnNoDiscoveredTests = true` here, unlike every other module.
    // This module's only test class is `@Tag("slow")`, and the default filter
    // above EXCLUDES slow — so the default run of this module discovers
    // nothing by design, and the flag would turn a correct "this module has
    // no fast tests" into a failed build. The floor in
    // `config/docs/test-runs-baseline.txt` records `0 0` for the same reason.
    // The fix is a second untagged fast test class, not a flag.
    // Was the default ~512 MB, then 3 GB. The heap is MEASURED, not chosen: the full
    // population dies with `OutOfMemoryError: Java heap space` at 1024 MB (with the
    // Kover agent attached), and 1536 MB carries the whole suite without one.
    // Forked test JVMs do NOT inherit org.gradle.jvmargs (that's the daemon only).
    // HeapDumpPath is module-local so parallel test runs don't overwrite each
    // other's dumps. ADR 2026-10-22-gradle-memory-budget.
    //
    // The number itself is READ, not written here: `config/docs/gradle-memory-budget.properties`
    // holds it, and the gate checks that this module's heap is the recorded one.
    maxHeapSize = testTaskHeap
    jvmArgs(
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=build/test-heap-dumps",
    )
    // Allure test reporting — results written to build/allure-results/
    // The listener reads `allure.results.directory` from the system properties, so
    // the results land flat in this directory instead of one level deeper
    // (`build/allure-results/allure-results/`), which is what every upload glob
    // and the report generator expect. See shared/build.gradle.kts for the full
    // explanation — and for why `workingDir` stays anyway.
    val allureDir =
        layout.buildDirectory
            .dir("allure-results")
            .get()
            .asFile
    systemProperty("allure.results.directory", allureDir.also { it.mkdirs() }.absolutePath)
    workingDir = allureDir
    // Absolute path to the fat JAR, needed by McpServerEndToEndTest because
    // workingDir above is build/allure-results/ and the test would otherwise look
    // for the JAR at build/allure-results/build/libs/mcp-server.jar.
    val jarPath =
        layout.buildDirectory
            .dir("libs/mcp-server.jar")
            .get()
            .asFile.absolutePath
    systemProperty("mcp-server.jar.path", jarPath)
    // The fat JAR is an input of the end-to-end test, not a precondition the
    // developer has to satisfy by hand. It used to be the latter: the test asked
    // whether the JAR was there and skipped itself when it was not, and a skipped
    // test is a silent green — the end-to-end coverage was gone and the run still
    // reported success. Building it here makes the absence of the JAR a broken
    // build, which is what it is.
    dependsOn(tasks.named("jar"))
}

// Produce a fat JAR with all runtime deps merged
tasks.named<Jar>("jar") {
    archiveFileName.set("mcp-server.jar")
    // The merged runtime classpath (Compose, Koog, Room) is over the 65535-entry
    // ZIP limit. Zip64 is the format's answer; the entry count is a property of the
    // dependency set, not of this module's own sources.
    isZip64 = true
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "com.singularity.todo.mcp.MainKt"
    }
    from({
        configurations.runtimeClasspath.get().map { jar ->
            if (jar.isDirectory) files(jar) else zipTree(jar)
        }
    })
    // A dependency's signature files do not survive being merged into another jar.
    // `META-INF/PFOPENSO.SF` (from `androidx.sqlite:sqlite-bundled-jvm`, which ships
    // a signed native library) digests the *original* jar's manifest entries, and the
    // merged jar has neither those entries nor those digests — so the JVM's jar
    // verifier rejects the whole archive:
    //
    //     java.lang.SecurityException: Invalid signature file digest for Manifest main attributes
    //
    // and `java -jar` dies before the server's main class loads. The end-to-end test
    // spawns the fat jar exactly that way, so every test in it failed with
    // "Connection closed".
    //
    // The signature has no meaning in the merged jar anyway: it authenticated the
    // original artefact, not this one, and the merged jar is not what anybody
    // verifies against a published signature. Dropping the signature files leaves the
    // classes untouched.
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC")
}

tasks.named("build") { dependsOn("jar") }

// distZip/distTar pack runtimeClasspath into lib/. The classpath contains the same
// Compose/Lifecycle/SavedState artifacts under BOTH androidx.* and org.jetbrains.*
// coordinates (same version, same file name, identical content) — e.g.
// androidx.compose.runtime:runtime-saveable-desktop vs org.jetbrains.compose.runtime:…
// Gradle's Zip default (FAIL) rejects that; keep the first copy, same as the fat-jar above.
tasks.withType<AbstractArchiveTask>().configureEach {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

// ---------------------------------------------------------------------------
// detekt — static analysis
// ---------------------------------------------------------------------------
// 2026-10-05: `ignoreFailures` was `true` here, so this task was invoked by
// ci.yml but could not fail a build — and it was absent from check.sh, so it
// never ran locally either. A gate that is wired but structurally incapable of
// failing is the same defect as a gate that is never invoked: both report a
// verdict nobody derived. It reports 0 findings, so enforcing it costs nothing
// today and starts costing something the moment it finds anything.
//
// The root configuration and the project's own rules, like every other module.
// The reduced configuration this module used to carry was a launcher module's
// exemption, and the module is not that any more.
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false // enforcing — a baseline covers accepted debt when there is one
    source.setFrom(
        "src/main/kotlin",
        "src/test/kotlin",
    )
}

// ---------------------------------------------------------------------------
// kover — code coverage
// ---------------------------------------------------------------------------
// No `reports { }` block: coverage is reported once, from the root project
// (settings-level Kover, see settings.gradle.kts). A per-project report here
// would be a second, differently-scoped number for the same code.
