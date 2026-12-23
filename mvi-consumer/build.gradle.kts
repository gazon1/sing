import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

/*
 * `:mvi-consumer` — the consumer proof for `:mvi` (#3271).
 *
 * A module that only compiles inside the application is not evidence of a reusable
 * package. This module is that evidence: it depends on `:mvi` and on nothing of the
 * application's — no `:shared`, no app DI, no feature or domain types, no app
 * coroutine factories. It defines its own state, intent, event and diagnostics, and
 * it drives the library through the public API only.
 *
 * Two things make it a proof rather than a sample:
 *
 * 1. the dependency graph is checked (`verifyConsumerBoundary`), because an import
 *    list cannot see a dependency nobody has used yet;
 * 2. the public surface is checked from the consumer's side (`ConsumerApiVisibilityTest`),
 *    because a helper that leaks into the public API is a promise the library does
 *    not mean to make.
 *
 * The guide that documents the contract this fixture exercises:
 * `docs/architecture/mvi-consumer-guide.md`. The boundary it proves:
 * `docs/architecture/mvi-library-boundary.md`.
 */
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.detekt)
}

kotlin {
    jvmToolchain(21)

    jvm()

    android {
        namespace = "com.singularity.mvi.consumer"
        compileSdk =
            libs.versions.sdk.compile.major
                .get()
                .toInt()
        minSdk =
            libs.versions.sdk.min
                .get()
                .toInt()

        compilerOptions {
            jvmTarget = JvmTarget.JVM_11
        }

        // Android host tests: the `commonTest` sources run on the Android target too,
        // on the JVM, with no emulator. Without this the Android target compiles the
        // fixture but never runs its checks, and "it compiles for Android" would be the
        // only thing anybody could claim about it.
        withHostTest {}
    }

    sourceSets {
        commonMain.dependencies {
            // The only project dependency, and the whole point: `:mvi` publishes the
            // runtime, and the fixture reaches nothing else. `api`, because the
            // fixture's own public API extends `MviViewModel`.
            api(project(":mvi"))
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            // `runTest`/`TestScope`/`advanceUntilIdle` — test-only, never a production
            // dependency. The library publishes no test helper of its own.
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
        }
    }
}

// The heap of this module's test JVMs, read from the one record that holds every
// module's. `scripts/check-memory-budget.py` is what keeps the two in step.
val memoryBudget =
    Properties().apply {
        rootProject.file("config/docs/gradle-memory-budget.properties").inputStream().use { load(it) }
    }
val testTaskHeap =
    memoryBudget.getProperty("test.heap.module.mvi-consumer")
        ?: throw GradleException(
            "config/docs/gradle-memory-budget.properties declares no test.heap.module.mvi-consumer — " +
                "the heap of this module's test tasks has to be recorded somewhere.",
        )

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = testTaskHeap
    // Discovering nothing is a configuration error, not a pass: the same rule every
    // module carries. A module whose tests nobody runs is the "works but is never
    // called" defect one layer down.
    failOnNoDiscoveredTests = true
    // The source-scan test reads the library's sources and this module's own, so it
    // needs to know where the tree is. A path in a system property, because a test
    // has no other way to find the checkout it runs in.
    //
    // The library's *source-set root*, not one source set: `:mvi` is a multiplatform
    // library, and a public type written in `jvmMain` or `androidMain` is published to
    // exactly the consumers a `commonMain` type is. The test discovers the production
    // source sets under this root and scans all of them, so a platform-specific
    // promise cannot go unwritten.
    systemProperty("mvi.consumer.mviSourceRoot", rootProject.file("mvi/src").absolutePath)
    systemProperty(
        "mvi.consumer.fixtureRoot",
        layout.projectDirectory
            .dir("src")
            .asFile.absolutePath,
    )

    // The library's tree is outside this module, so it is a dependency Gradle cannot
    // see: nothing in this module's compilation depends on `:mvi`'s *sources*, only on
    // its compiled classes. Without the declaration the test task would report
    // UP-TO-DATE after `:mvi`'s sources changed, and the API-visibility verdict would
    // be a stale one — the gate would look green while describing a file it never
    // re-read.
    //
    // The whole source-set root, not `commonMain`: a file added to a platform source
    // set changes the published surface just as much as one added to `commonMain`.
    inputs
        .dir(rootProject.file("mvi/src"))
        .withPropertyName("mvi.consumer.mviSourceRoot")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

detekt {
    // The minimal configuration, not the application's: the custom rule sets are
    // application policies — "every ViewModel has a crash reporter", "no Koin in a
    // test" — and a consumer outside the application has neither a crash reporter
    // nor Koin. Holding the fixture to them would fail it for a reason that has
    // nothing to do with the library. The style and correctness rules still apply.
    config.setFrom(rootProject.file("config/detekt/detekt-minimal.yml"))
    buildUponDefaultConfig = true
    ignoreFailures = false
    source.setFrom("src/commonMain/kotlin", "src/commonTest/kotlin", "src/jvmTest/kotlin")
}

// ---------------------------------------------------------------------------
// The consumer boundary, verified as a graph (#3271)
// ---------------------------------------------------------------------------
// An import list cannot see a dependency nobody has used yet. Adding
//
//     commonMain.dependencies { implementation(project(":shared")) }
//
// to this file compiles, changes no source, and leaves the import scan green —
// while the fixture now reaches the entire application. The acceptance criterion
// is about the *dependency*, so it is checked where dependencies exist.
//
// The list is a list of coordinates, not a prefix: a prefix accepts every name
// under it, and the point is that a new coordinate is a deliberate edit to this
// list. The list is `:mvi`'s own production graph, because the fixture adds
// nothing to it: the same coordinates, one project dependency deeper.
val verifyConsumerBoundary =
    tasks.register("verifyConsumerBoundary") {
        group = "verification"
        description = "Fails when the consumer fixture reaches anything but :mvi."

        // Every production source set the module has, not just `commonMain`. A
        // dependency added to `androidMain` or `jvmMain` is on that target's
        // classpath, so a check of the common graph alone leaves the
        // target-specific half of the boundary unguarded.
        val productionSourceSets =
            listOf("commonMain", "androidMain", "jvmMain").filter { name ->
                configurations.findByName("${name}ResolvableDependenciesMetadata") != null
            }
        check(productionSourceSets.isNotEmpty()) {
            "MviConsumerBoundary: this module declares no production source set at all, so there " +
                "is no graph to judge."
        }

        val allowedCoordinates =
            listOf(
                // `:mvi`'s two declared dependencies.
                "org.jetbrains.kotlinx:kotlinx-coroutines-core",
                "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel",
                // Their transitive closure: the stdlib, coroutines' own atomicfu, and the
                // three AndroidX artifacts lifecycle-viewmodel depends on.
                "org.jetbrains.kotlinx:atomicfu",
                "org.jetbrains.kotlin:kotlin-stdlib",
                "androidx.lifecycle:lifecycle-viewmodel",
                "androidx.annotation:annotation",
                "androidx.collection:collection",
            )

        // Exact coordinates, matched exactly: a prefix check accepts
        // `kotlinx-coroutines-core-extra`, and a list whose whole purpose is that
        // every accepted name was written down has no holes in it.
        //
        // No variant normalization is needed: the `…ResolvableDependenciesMetadata` view
        // resolves plain module names.
        val graphs = productionSourceSets.map { configurations.named("${it}ResolvableDependenciesMetadata") }
        val sourceSetNames = productionSourceSets
        // Resolution state is only known at execution time, so this task cannot be cached.
        notCompatibleWithConfigurationCache("Reads dependency resolution state.")

        // The one project dependency the fixture is allowed: the library itself. Named
        // separately from the module coordinates, because a project dependency and a
        // module dependency are different kinds of reach — and the point of the check
        // is that reaching the *application* is what must fail.
        val allowedProjectPaths = setOf(":mvi")

        val graphFile = layout.buildDirectory.file("reports/mvi-consumer-boundary.json")
        val report = layout.buildDirectory.file("reports/mvi-consumer-boundary.txt")

        // The judge and the exec service are read at configuration time and kept as
        // locals of this block. A `doLast` body that reaches the build script's own
        // scope (`rootProject`, `providers`) makes Gradle serialize the script object,
        // and it cannot: the whole invocation loses its configuration cache entry
        // over one line that could have been read earlier.
        val judgeScript = rootProject.file("scripts/verify-consumer-boundary.py").absolutePath
        val execOps: ExecOperations = project.serviceOf()

        doLast {
            val resolved = mutableListOf<Map<String, Any>>()

            graphs.forEachIndexed { index, graph ->
                val sourceSet = sourceSetNames[index]
                val configuration = graph.get()

                // The resolved COMPONENT graph, not the resolved artifacts.
                //
                // An artifact view enumerates artifacts, and a component that produces
                // no artifact is invisible to it. A platform/BOM contributes
                // constraints and no artifact, so
                //
                //     implementation(platform("org.example:dependency-platform:1.0"))
                //
                // puts a component in the graph that the artifact list never mentions —
                // and a check built on the artifact list passes over a dependency the
                // fixture now has. The component graph names every component that was
                // resolved, the platform included, which is the whole inventory the
                // boundary is about.
                //
                // `resolutionResult` is lenient in the way the artifact view was: a
                // coordinate that does not resolve comes back as an unresolved
                // dependency rather than as an exception, so it can be named and the
                // check can say what it could not judge.
                val resolution = configuration.incoming.resolutionResult

                // The root component is the fixture itself, not a dependency it
                // reaches: it is in the graph because everything else hangs off it.
                val rootId = resolution.root.id

                val seen = sortedSetOf<String>()
                resolution.allComponents.forEach { component ->
                    val id = component.id
                    if (id == rootId) return@forEach
                    seen +=
                        when (id) {
                            is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                            is ProjectComponentIdentifier -> "project ${id.projectPath}"
                            else -> id.displayName
                        }
                }

                val failures =
                    resolution.allDependencies
                        .filterIsInstance<UnresolvedDependencyResult>()
                        .map { failure -> failure.failure?.message ?: failure.attempted.toString() }

                resolved +=
                    mapOf(
                        "name" to sourceSet,
                        "coordinates" to seen.toList(),
                        "failures" to failures,
                    )
            }

            // The task resolves; the rules judge. The rules live in a script with
            // tests, because rules inside a `doLast` block can only be seen working
            // by breaking the build on purpose — and the failure modes that matter
            // here (an unresolved coordinate, an empty graph, a project dependency
            // nobody wrote down) are exactly the ones nobody notices by eye.
            graphFile
                .get()
                .asFile
                .apply {
                    parentFile.mkdirs()
                    writeText(
                        JsonOutput.toJson(
                            mapOf(
                                "allowedCoordinates" to allowedCoordinates,
                                "allowedProjectPaths" to allowedProjectPaths.toList(),
                                "sourceSets" to resolved,
                            ),
                        ),
                    )
                }

            // The judge writes the report before the verdict, so a failing run
            // leaves the evidence behind: a reader asking "what did it actually
            // reach?" gets an answer from the file, not only from the message.
            // `ExecOperations.exec` runs the process now and throws when it fails.
            // The lazy alternative (`providers.exec`) is a trap here: a provider
            // nobody queries never runs the process, so the judge would never
            // speak, the report would never be written, and the task would report
            // green over a graph nobody looked at.
            //
            // The judge's verdict goes to stderr. Forwarded into the build log,
            // because "exit value 1" on its own says nothing about which
            // dependency broke the boundary.
            execOps.exec {
                commandLine(
                    "python3",
                    judgeScript,
                    "--graph",
                    graphFile.get().asFile.absolutePath,
                    "--report",
                    report.get().asFile.absolutePath,
                )
                errorOutput = System.out
            }
        }
    }

// Deliberately NOT `check.dependsOn(...)`: the task resolves dependency graphs,
// which is only knowable at execution time, so it is incompatible with the
// configuration cache — and an incompatible task in a build discards the cache
// entry for the WHOLE invocation.
//
// So it runs where the loop already runs such checks: as its own step in `hk.pkl`
// and as part of this module's checks in `scripts/changed-modules.py`. `:mvi`'s
// own boundary check is wired the same way, for the same reason.
