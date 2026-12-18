import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.util.Properties

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.detekt)
    id("io.insert-koin.compiler.plugin")
    `maven-publish`
}

val desktopAppVersion = (project.findProperty("desktopAppVersion") as String?) ?: "0.1.0"

// `desktopAppVersion` and `packageVersion` are different properties on purpose, and
// until 2026-10-16 the release pipeline set only the second. The package then declared
// 0.2.1 while every jar inside it reported 0.1.0 through `-Dsingularity.version`, which
// is what `singularity-todo --version` prints and what the in-app update gate compares
// against the releases feed. A user who installed the 0.2.1 package was told 0.1.0
// forever. The install-and-smoke step in release.yml now runs the installed launcher
// and asserts this value, which is the only check that could have caught it.
val desktopAppVersionCode =
    (project.findProperty("desktopAppVersionCode") as String?)?.toIntOrNull() ?: 0

// The sha of the checkout the desktop was built from.
//
// The Android app carries its sha in `versionName` ("0.1.0+g<sha>"), and the
// phone's frame-time report names the build it measured through that string.
// The desktop has no manifest to carry it, so the test JVM is told the sha
// instead: the desktop frame-time report has to name the build it measured
// just as the phone's does, or the two numbers cannot be compared.
//
// Read through providers.exec rather than a bare `git` call: the configuration
// cache snapshots the filesystem, so a value read by running git at
// configuration time goes stale exactly when the commit changes. An absent git
// (a source tarball, a CI export) yields "unknown", and the measurement that
// cannot name its build fails loudly instead of publishing a nameless number.
val desktopGitSha: Provider<String> =
    providers
        .exec {
            commandLine("git", "rev-parse", "--short=12", "HEAD")
        }.standardOutput.asText
        .map { it.trim() }
        .orElse("unknown")

val coroutinesDebugAgent =
    configurations.create("coroutinesDebugAgent") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }

koinCompiler {
    // userLogs = true // uncomment to see detected definitions during development
}

// The stability contract — the shared list of types the Compose compiler
// treats as stable. It must be the same file `shared` uses: two contracts
// would mean two answers to "is this parameter stable", and the desktop
// module is where the composable-level tests run.
//
// `stabilityConfigurationFiles` (plural) rather than `stabilityConfigurationFile`
// (singular): the singular form is deprecated and fails the build with an
// error in this compiler version.
val composeStabilityConfiguration: RegularFile =
    rootProject.layout.projectDirectory.file("config/compose/stability_config.conf")

composeCompiler {
    stabilityConfigurationFiles.addAll(composeStabilityConfiguration)
}

// The contract is a compiler input, but the Compose compiler plugin passes it
// as a plugin option — and plugin options are not part of the compile task's
// up-to-date inputs. Without this declaration, editing the contract leaves the
// compilation UP-TO-DATE: the new classification never reaches the bytecode,
// and a contract change looks like it took effect when nothing changed.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    inputs
        .file(composeStabilityConfiguration)
        .withPropertyName("composeStabilityConfiguration")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

kotlin {
    // The app runs on 21 — the JDK gradle-daemon-jvm.properties pins the daemon
    // to, and the only one desktop flows are verified on. Toolchaining here
    // makes that independent of whichever JDK happens to launch Gradle (the
    // launcher on this host is 25), so compile, test forks and `run` all use 21
    // without relying on daemon inheritance (#413).
    jvmToolchain(21)

    // Compose stability report — an audit instrument, not a gate. See the
    // matching block in `shared/build.gradle.kts` for why it is opt-in and why
    // nothing in CI reads it.
    compilerOptions {
        if (providers.gradleProperty("composeStabilityReport").orNull?.toBoolean() == true) {
            freeCompilerArgs.addAll(
                listOf(
                    "-P",
                    "plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=" +
                        layout.buildDirectory
                            .dir("compose_compiler_reports/desktop")
                            .get()
                            .asFile.absolutePath,
                ),
            )
        }
    }
}

sourceSets {
    test {
        java.srcDirs("src/jvmTest")
        dependencies {
            implementation(libs.compose.ui.test)
            implementation(libs.compose.ui.tooling.preview)
            // The resource environment the app reads its words in. `:shared`
            // declares components-resources as `implementation`, so the type is
            // not visible transitively — and the test that switches the language
            // under a screen has to name it.
            implementation(libs.compose.components.resources)
            // NavDisplay — the nested-entry ViewModel scope test renders one.
            // :shared declares nav3 as `implementation`, so it is not visible
            // transitively here.
            implementation(libs.androidx.navigation3.ui.desktop)
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.koin.core)
            // KoinContext — the per-test KoinApplication host the desktop flow
            // tests mount the production App() inside. :shared declares koin-compose
            // as `implementation`, so it is not visible transitively here.
            implementation(libs.koin.compose)
            // The `viewModel` definition DSL, for the tests that replace a
            // ViewModel binding. :shared declares koin-compose-viewmodel as
            // `implementation`, so it is not visible transitively here.
            implementation(libs.koin.compose.viewmodel)
            // Date arithmetic in the calendar flows. Same reason as koin-compose.
            implementation(libs.kotlinx.datetime)
            // ViewModel is the supertype of every VM under test; :shared declares
            // it as `implementation`, so it is not visible transitively.
            implementation(libs.androidx.lifecycle.viewmodel.compose)
            // TestLogging installs a Kermit writer, for the same reason.
            implementation(libs.kermit)
            // GenuiSurface collects with collectAsStateWithLifecycle, which needs a
            // LifecycleOwner. The app's window supplies one; a bare setContent does not, so the
            // harness has to provide its own or every surface renders nothing and every assertion
            // fails on a missing node rather than on anything the test is about.
            implementation(libs.androidx.lifecycle.runtime.compose)
            // The GenUI render harness exposes data-model values (JsonElement, JsonObject) to
            // assert what a bound field wrote; :shared declares serialization as
            // `implementation`, so it is not visible transitively.
            implementation(libs.kotlinx.serialization.json)
            // No vintage engine: every desktop test is Jupiter (`kotlin.test.Test`).
            // Under vintage, `org.junit.jupiter.api.Tag` was invisible to
            // `includeTags(...)`, so `-Ptest.population=full` silently selected 4 of 28
            // classes — see the note on `failOnNoDiscoveredTests` above.
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(libs.junit.jupiter.params)
            // The JUnit Platform launcher: the retry policy test runs a case in a
            // real JUnit Platform run of its own, because the final JUnit status
            // of a failing test is something a test that catches the failure
            // itself cannot see (#3433).
            implementation(libs.junit.platform.launcher)
            testImplementation(libs.kotlinx.coroutines.debug)
            // Allure test reporting — generates JSON results for CI integration
            implementation(libs.allure.kotlin.junit5)
            // The database classes moved out of :shared into :core-database, which
            // :shared declares as `implementation`; the tests name it directly.
            implementation(project(":core-database"))
            // The shared synthetic backup dataset generator (#3090): the desktop
            // baseline restores the same dataset the phone measures, instead of
            // seeding rows of its own.
            implementation(project(":import-cli"))
        }
    }
}

dependencies {
    implementation(project(":shared"))

    // The shared sync server (#2686) — the double the two-instance harness drives.
    // It is a test dependency and nothing else: the shipped desktop artefact must
    // not carry a fake sync server.
    testImplementation(project(":shared-test-fixtures"))

    // Google ADK (Agent Development Kit) for Kotlin — the spike of #3774.
    //
    // A test dependency and nothing else: the shipped desktop artefact must not
    // carry an agent framework. The spike runs in this module's JVM test
    // environment — the same runtime the desktop flows are verified on — and drives
    // the app's own `AppTool` implementations through ADK's tool API. The report
    // `docs/research/3774-adk-jvm-desktop-spike.md` says whether ADK earns a place in
    // the shipped runtime.
    //
    // It is declared HERE and not in the `sourceSets` block above on purpose: that
    // block's `dependencies` handler is the project's own, so an `implementation`
    // written there lands on the shipped runtime classpath.
    testImplementation(libs.google.adk.kotlin.core)

    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.koin.core)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    // The editor library is a *test* dependency here, and only a test dependency:
    // the adapter that owns it lives in :shared, and no production source of the
    // desktop app names the library. Its tests drive the library's surfaces
    // directly, which is what a test of the adapter is allowed to do.
    //
    // It was `implementation` before, and that put the library on the compile
    // classpath of production desktop code that has no business naming it. The
    // runtime still finds it: :shared declares it as `implementation`, and an
    // implementation dependency is on the runtime classpath of everything that
    // consumes the module.
    testImplementation(libs.rich.editor.compose)
    implementation(libs.compose.material)
    implementation(libs.coil.compose)
    implementation(libs.clikt)

    implementation(libs.compose.ui.tooling.preview)

    // Room for desktop database
    implementation(libs.androidx.room3.runtime)
    implementation(libs.androidx.sqlite)
    implementation(libs.sqlite.jdbc)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Navigation 3 — the deep-link request type lives in the runtime, and the
    // entry point turns the `--deeplink=` argument into one. `:shared` declares
    // nav3 as `implementation`, so it is not visible transitively.
    implementation(libs.androidx.navigation3.runtime)
}

compose.desktop {
    application {
        mainClass = "com.singularity.todo.MainKt"

        jvmArgs(
            "-Xms64m",
            "-Xmx512m",
            "-XX:+UseG1GC",
            "-XX:MaxGCPauseMillis=50",
            "-XX:G1HeapRegionSize=8m",
            "-XX:+UseStringDeduplication",
            "-XX:+HeapDumpOnOutOfMemoryError",
            "-XX:HeapDumpPath=/tmp/singularity-oom.hprof",
            "-Dskia.cache.size=32768",
            "-Dsun.awt.disableMixing=true",
            "-XX:SoftRefLRUPolicyMSPerMB=1",
            "-Dfile.encoding=UTF-8",
            "-Dsingularity.version=$desktopAppVersion",
            "-Dsingularity.version.code=$desktopAppVersionCode",
        )

        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Msi)
            packageName = "singularity-todo"

            // `packageVersion` is the shared, MSI-safe string: MSI accepts only
            // X.Y.Z, so a prerelease tag loses its suffix here.
            val sharedPackageVersion =
                (project.findProperty("packageVersion") as String?) ?: "0.1.0"
            packageVersion = sharedPackageVersion

            // Linux has its own per-format version property in Compose 1.12.2.
            // Both formats must receive `0.2.2~rc.1`: RPM orders `0.2.2rc.1`
            // ABOVE `0.2.2`, which blocked an RC-to-final upgrade; `~` sorts a
            // prerelease below its final release in both RPM and Debian.
            val linuxVersion =
                (project.findProperty("linuxPackageVersion") as String?) ?: sharedPackageVersion
            linux {
                debPackageVersion = linuxVersion
                rpmPackageVersion = linuxVersion
            }

            modules("jdk.unsupported")
            includeAllModules = false
        }
    }
}

// The screen-inspector host capability for the desktop entry point is a build-time
// decision: the host is compiled in only when the build passes
// `-Psingularity.inspector.host.enabled=true`. It is generated into the source set so the
// runtime gate never resolves a user-overridable JVM property.
//
// The property is not the release boundary by itself. "The release pipeline passes
// nothing" is a convention, and a convention is not an invariant: `:desktopApp:packageDeb
// -Psingularity.inspector.host.enabled=true` produces a distributable package with a
// remote-control host compiled in, which is the exact artefact the Issue forbids. So the
// packaging path refuses the combination instead of relying on nobody passing it — see
// the `package*`/`createDistributable*` guard below.
val desktopInspectorHostEnabled =
    providers
        .gradleProperty(
            "singularity.inspector.host.enabled",
        ).orElse("false")
        .get()
        .toBoolean()

val desktopInspectorHostBuildDir = layout.buildDirectory.dir("generated/src/main/kotlin")

val generateDesktopInspectorHostBuildConfig =
    tasks.register("generateDesktopInspectorHostBuildConfig") {
        val generatedRoot = layout.buildDirectory.get().asFile
        val hostEnabled = desktopInspectorHostEnabled
        // Declared so Gradle tracks this task as a real generation step: without an
        // output the task always runs, and without an input a changed property does not
        // invalidate it. The property is the input, the directory is the output.
        inputs.property("singularity.inspector.host.enabled", hostEnabled)
        outputs.dir(generatedRoot.resolve("generated/src/main/kotlin"))
        doLast {
            val dir = generatedRoot.resolve("generated/src/main/kotlin").resolve("com/singularity/todo")
            dir.mkdirs()
            dir.resolve("DesktopInspectorHostBuildConfig.kt").writeText(
                "package com.singularity.todo\n\n" +
                    "object DesktopInspectorHostBuildConfig {\n" +
                    "    const val INSPECTOR_HOST_ENABLED: Boolean = $hostEnabled\n" +
                    "}\n",
            )
        }
    }

sourceSets["main"].kotlin.srcDir(desktopInspectorHostBuildDir.get().asFile)

tasks.named("compileKotlin") {
    dependsOn(generateDesktopInspectorHostBuildConfig)
}

// The packaging tasks produce what a user installs, so they are the release boundary.
// `compileKotlin` is deliberately not guarded — a developer who wants a host-enabled
// build still has `:desktopApp:run` and the test tasks. The refusal is a `doFirst` and
// not a configuration-time check: this must break the packaging task, not every task in
// a host-enabled checkout.
//
// Everything the closure needs is captured into a local `Boolean` inside the
// `configureEach` block. A `doFirst` that reads a script-level `val` — the property below,
// a task reference, `project` — makes the task unserializable for the configuration
// cache, and `org.gradle.configuration-cache.problems=fail` turns that into a red build in
// whichever invocation reuses or stores the entry.
val desktopInspectorHostInPackagedArtifacts = desktopInspectorHostEnabled
tasks
    .matching {
        it.name.startsWith("package") || it.name.startsWith("createDistributable")
    }.configureEach {
        // Locals, not script properties: these are what the task action captures.
        val releaseArtifact = "${project.path}:$name"
        val hostInArtifacts = desktopInspectorHostInPackagedArtifacts
        doFirst {
            if (hostInArtifacts) {
                throw GradleException(
                    "$releaseArtifact is a distributable release artefact, and the " +
                        "screen-inspector host is a development/test capability that must not be " +
                        "compiled into one. Package without " +
                        "-Psingularity.inspector.host.enabled=true; use `:desktopApp:run` or a test " +
                        "task for a host-enabled build.",
                )
            }
        }
    }

// ---------------------------------------------------------------------------
// D1 (#686): Patch jpackage's postinst to be a no-op.
//
// jpackage generates a postinst that calls `xdg-desktop-menu install`, which exits 3
// on a headless Debian system because neither /usr/share/desktop-directories nor
// /usr/share/applications is writable and XDG_DATA_DIRS="" prevents the fallback.
// The menu entries the package installs are unused on a headless install.
//
// `linuxConfig { postinstScript = … }` does not exist in compose-desktop 1.12.0,
// so we patch the .deb after packageDeb creates it using standard Debian tools.
// ---------------------------------------------------------------------------

val patchDebPostinst =
    tasks.register<DefaultTask>("patchDebPostinst") {
        // Run after packageDeb. Not all formats produce a .deb, so the glob inside
        // is the only part that can tolerate being a no-op when no .deb exists.
        // packageDeb is created lazily by the compose-desktop plugin, so we access it
        // by name string rather than a typed reference.
        dependsOn("packageDeb")

        // Resolve at configuration time so the doLast closure captures a plain File
        // (config-cache serializable) instead of a Gradle script object reference.
        val buildDir = layout.buildDirectory.asFile.get()

        doLast {
            val debDir = buildDir.resolve("compose/binaries/main/deb")
            val debFiles =
                debDir.listFiles { _, name -> name.endsWith(".deb") }
                    ?: error("No .deb files found in $debDir — packageDeb must run first")

            for (debFile in debFiles) {
                val tmpDir = buildDir.resolve("tmp-deb-patch/${debFile.nameWithoutExtension}")
                tmpDir.mkdirs()
                try {
                    // Use ProcessBuilder directly — avoids any Gradle DSL scope issues inside doLast.
                    val run = { cmd: List<String> ->
                        val pb = ProcessBuilder(cmd)
                        pb.redirectErrorStream(true)
                        val result = pb.start().waitFor()
                        if (result != 0) error("Command failed: $cmd  (exit $result)")
                    }

                    // Extract the package data and control files.
                    run(listOf("dpkg-deb", "-x", debFile.absolutePath, tmpDir.absolutePath))
                    run(listOf("dpkg-deb", "-e", debFile.absolutePath, "$tmpDir/DEBIAN"))

                    val postinst = tmpDir.resolve("DEBIAN/postinst")
                    if (postinst.exists()) {
                        // Replace with a no-op that handles all standard dpkg trigger arguments.
                        // jpackage's original postinst called xdg-desktop-menu, which aborts on
                        // headless Debian (no desktop-directories). This one just exits 0 (#686).
                        postinst.writeText(
                            """#!/bin/bash
case "$1" in
    configure|abort-upgrade|abort-remove|abort-deconfigure)
        exit 0
        ;;
esac
""",
                        )
                        postinst.setExecutable(true)
                    }

                    // Repack the .deb in-place, replacing the original.
                    run(listOf("dpkg-deb", "-b", tmpDir.absolutePath, debFile.absolutePath))
                } finally {
                    tmpDir.deleteRecursively()
                }
            }
        }
    }

// patchDebPostinst dependsOn "packageDeb" directly, so running
// `packageDeb` automatically runs the patch too.
afterEvaluate {
    tasks.findByName("packageDeb")?.finalizedBy(patchDebPostinst)
}

// ---------------------------------------------------------------------------
// detekt — static analysis (semantics; formatting is ktlint CLI)
// ---------------------------------------------------------------------------
detekt {
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/baseline-desktopApp.xml")
    ignoreFailures = false // PR 3.3: enforcing — baseline covers accepted debt
    source.setFrom("src/main/kotlin", "src/jvmTest/kotlin")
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
    memoryBudget.getProperty("test.heap.module.desktopApp")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no test.heap.module.desktopApp — " +
                "the heap of this module's test tasks has to be recorded somewhere.",
        )

// JUnit Platform (Jupiter) — enables @Tag, @Nested, @ParameterizedTest, @TempDir, @AutoClose
tasks.withType<Test>().configureEach {
    // The build capability the generated constant carries, handed to the test JVM.
    //
    // `DesktopInspectorHostBuildConfigTest` asserts that the constant matches this property
    // in *both* directions: a default build must generate `false`, and a build that passed
    // `-Psingularity.inspector.host.enabled=true` must generate `true`. A test that only
    // asserted `false` would fail the explicitly supported host-enabled development build
    // — the configuration this module is meant to be exercised in.
    systemProperty("singularity.inspector.host.enabled", desktopInspectorHostEnabled.toString())

    // The build the desktop test JVM runs, named for the measurement.
    //
    // The desktop frame-time report has to say which build it measured on -
    // the issue asks for the build variant and the version next to the
    // numbers, and a number without them describes an unknown build. The
    // phone's report gets the same facts from the manifest; the desktop has
    // no manifest, so the build hands them to the test JVM.
    systemProperty("singularity.build.version", desktopAppVersion)
    systemProperty("singularity.build.gitSha", desktopGitSha.get())

    // Before every class here was tagged, `includeTags("fast","slow")` selected nothing
    // and this task still reported BUILD SUCCESSFUL. Discovering zero tests is a
    // configuration error, not a pass — see also `TestTagCoverageTest`.
    failOnNoDiscoveredTests = true

    // `RetryCases` is a FIXTURE, not a suite member, and the suite's own
    // docstring says so: the bodies below are supposed to fail, and they are
    // executed by `DesktopRetryPolicyTest` in a JUnit Platform run of its own,
    // which is the only way to see the final JUnit status of a failing test.
    //
    // The outer run used to pick the class up anyway (its file is deliberately
    // not named `*Test.kt`, but the JUnit Platform discovers by annotation,
    // not by name), and each of its six methods then ABORTED on its
    // `assumeTrue` guard: six skipped tests in the report, every local run.
    // `scripts/check-test-runs.py` reads a skipped test as lost coverage
    // (its ceiling is 0 across the board), so the local lane has been red on
    // that step since the class landed — the coverage was never lost, the
    // count was wrong.
    //
    // Excluding the class from THIS task realises the documented intent: the
    // suite does not contain it, and the in-process launcher still runs it —
    // the filter is Gradle's, and the launcher does not read it.
    filter { excludeTestsMatching("com.singularity.todo.test.RetryCases") }

    // The test JVM is headless BY CONSTRUCTION, not by accident of the host.
    //
    // AppVersionGateScreenTest calls openUpdatePageOnDesktop(), which reaches
    // Desktop.getDesktop().browse(...). On a host where a display is reachable
    // (DISPLAY=:0 here) that launches a REAL browser: Firefox starts, crashes
    // with a minidump, and the Gradle test worker hangs forever — two full
    // check.sh runs were lost to it, each sitting in :desktopApp:test for 30+
    // minutes with no progress. The test is written to absorb HeadlessException,
    // which is what a headless JVM does, so the headless path is the intended
    // one; the hang was the environment leaking into the test.
    //
    // java.awt.headless=true makes Desktop.getDesktop() throw HeadlessException
    // directly, so the test exercises the branch it was written for. This is a
    // system property of the forked test JVM only — the `:desktopApp:run`
    // application task is not a Test task and is unaffected (it still needs
    // xvfb-run -a for its own window).
    systemProperty("java.awt.headless", "true")

    useJUnitPlatform {
        // Desktop UI tests mount the whole production App(). The graph is built
        // per test from testPlatformModule() — FakeAppDatabase plus inert ports —
        // so no test reads or writes ~/.singularity-todo.
        systemProperty("junit.jupiter.execution.parallel.enabled", "true")
        systemProperty("junit.jupiter.execution.parallel.mode.default", "same_thread")
        systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "same_thread")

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
    // Forward the opt-in test switches from the Gradle CLI into the forked test JVM.
    // A `-D` on the Gradle command line configures the daemon, not the test
    // process, so opt-in test switches would otherwise be silently ignored —
    // the flag parses fine and simply has no effect, which is worse than a
    // hard failure.
    //
    // These MUST go through `providers.systemProperty(...)`, not
    // `System.getProperty(...)`: the configuration cache snapshots plain
    // System.getProperty reads at configuration time, so a CLI flag added later
    // silently never reached the test JVM while the cached configuration was
    // reused. Provider reads are tracked as configuration inputs — changing the
    // flag invalidates the cache and the new value lands in the fork.
    listOf(
        "singularity.test.log",
        "singularity.test.screenshot",
        "singularity.test.steps",
        "singularity.test.a11y",
        "singularity.test.baseline",
        "singularity.ui.dumpTree",
        "retry.maxAttempts",
        "retry.failOnPassedAfterRetry",
    ).forEach { key ->
        systemProperty(key, providers.systemProperty(key).orElse("").get())
    }

    // mergeReruns=true: retry attempts are merged into one <testcase> element with a
    // <flakyFailure> child. This prevents check-test-runs.py from double-counting retries
    // and ensures the annotation script sees one entry per test method.
    // The setting itself lives in the root `build.gradle.kts`, where every test task
    // gets it; the reader in `scripts/src/traceability/junit_xml.py` depends on it.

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

    // Parallelism across PROCESSES, not within one.
    //
    // Jupiter stays in `same_thread` mode above: the desktop harness mounts the
    // whole app per test and the Koin graph is per-JVM state, so two classes
    // sharing a JVM is a race. Gradle's forks are separate JVMs with separate
    // graphs, so the classes that used to run one after another now run at the
    // same time without sharing anything.
    //
    // The count is the recorded one, beside the heap it multiplies: four forks
    // of 1536 MB is 6 GB, which is what the budget allows.
    val budgetForks = memoryBudget.getProperty("test.forks.module.desktopApp")?.toIntOrNull() ?: 4
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, budgetForks)
    jvmArgs(
        "-XX:+HeapDumpOnOutOfMemoryError",
        "-XX:HeapDumpPath=build/test-heap-dumps",
        // #413/#414 stack-depth probe: the startup StackOverflowError was
        // attributed to deep Compose + Koin entry composition. 4 MB rules depth
        // out as the cause — a recurrence under this flag falsifies the
        // stack-depth hypothesis instead of silently "fixing" it.
        "-Xss4m",
    )
    // -javaagent for kotlinx-coroutines-debug: required for JDK 21+ compatibility;
    // DebugProbes.install() emits a dynamic-loading warning on JDK 21 and fails on JDK 22+.
    // Resolved eagerly as a plain String (not via CommandLineArgumentProvider) to avoid
    // capturing the Gradle script object, which breaks the configuration cache.
    val coroutinesDebugAgentPath: String =
        configurations
            .named("coroutinesDebugAgent")
            .get()
            .resolve()
            .single { it.name.contains("debug") && it.name.endsWith(".jar") }
            .absolutePath
    jvmArgs("-javaagent:$coroutinesDebugAgentPath")
    // Allure test reporting — results written to build/allure-results/
    // (#694) Eagerly resolved absolute path so the system property is a plain String,
    // not a Provider — systemProperty does not call `.get()` on a Provider the way
    // workingDir does, so lazy resolution silently did nothing before.
    val allureDir =
        layout.buildDirectory
            .dir("allure-results")
            .get()
            .asFile.absoluteFile
    systemProperty("allure.results.directory", allureDir.also { it.mkdirs() }.absolutePath)
}

dependencies {
    detektPlugins(project(":detekt-rules")) // PassThroughUseCaseRule — flags thin wrappers in *UseCase.kt
    coroutinesDebugAgent(libs.kotlinx.coroutines.debug)
}

// ─────────────────────────────────────────────────────────────────────────────
// The measurement of the ADK spike (#3774).
//
// What an agent framework would cost the shipped desktop application: the time a turn
// takes, the heap it holds and the classes it loads — measured in the desktop's own
// JVM, on the same JVM arguments the packaged application runs with.
//
// It is a measurement, not a gate: it prints a report and asserts nothing (see the
// spike's findings in `docs/research/3774-adk-jvm-desktop-spike.md`).
val adkSpikeBenchmark =
    tasks.register<JavaExec>("adkSpikeBenchmark") {
        group = "verification"
        description = "Measures the cost of the ADK runtime in the desktop JVM (#3774)."
        mainClass.set("com.singularity.todo.spike.adk.AdkSpikeBenchmarkKt")
        classpath = sourceSets["test"].runtimeClasspath
        jvmArgs(
            "-Xms64m",
            "-Xmx512m",
            "-XX:+UseG1GC",
            "-XX:MaxGCPauseMillis=50",
            "-XX:+HeapDumpOnOutOfMemoryError",
            "-XX:HeapDumpPath=build/heap-dumps",
            "-Dfile.encoding=UTF-8",
        )
    }

// ---------------------------------------------------------------------------
// kover — code coverage
// ---------------------------------------------------------------------------
// Configuration lives in settings.gradle.kts: one aggregated report for the whole
// build, so the flow tests here count towards the shared screens they render.
// No `kover { }` block: see settings.gradle.kts. Declaring the project plugin
// here would fail with "an extension already registered with that name" — the
// settings-level plugin applies it to every project itself.
