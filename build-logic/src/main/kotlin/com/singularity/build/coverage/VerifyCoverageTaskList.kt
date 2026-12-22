package com.singularity.build.coverage

import com.singularity.build.testing.testsIn
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType

// The coverage denominator follows live project dependencies and the already
// collected source-set model, including plugin-created Android test tasks.
// The verifier runs independently of the expensive instrumented test suite.
abstract class VerifyCoverageTaskList : DefaultTask() {
    @get:Input
    abstract val denominator: SetProperty<String>

    @get:Input
    abstract val measured: SetProperty<String>

    @get:Input
    abstract val requiredTests: MapProperty<String, List<String>>

    @get:Input
    abstract val testRoots: MapProperty<String, List<String>>

    @get:Internal
    abstract val checkout: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testSources: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val root = checkout.get().asFile
        val measuredTests = measured.get()
        val missing =
            denominator.get().flatMap { module ->
                val hasSources =
                    testRoots.get().getValue(module).any { directory ->
                        root.resolve(directory).walkTopDown().any { it.isFile && it.extension in setOf("kt", "java") }
                    }
                if (!hasSources) {
                    emptyList()
                } else {
                    val required = requiredTests.get().getValue(module)
                    if (required.isEmpty()) listOf("$module (no test task)") else required - measuredTests
                }
            }
        check(missing.isEmpty()) {
            "koverReport does not run tests of projects in the coverage denominator: ${missing.sorted()}"
        }
        logger.lifecycle(
            "Coverage task list: measured ${measured.get().sorted()}, denominator ${denominator.get().sorted()}",
        )
    }
}

class CoverageVerification(private val root: Project) {
    fun register(collectedRows: List<String>) {
        root.tasks.register<VerifyCoverageTaskList>("verifyCoverageTaskList") {
            group = "verification"
            description = "Checks the coverage measurement against the live Gradle model."
            val report = root.tasks.named("koverReport").get()
            val declared = report.taskDependencies.getDependencies(report)
            check(declared.any { it.path == ":koverXmlReport" && it.enabled }) {
                "koverReport does not write the XML report"
            }
            val testDependencies = declared.filter { it.path != ":koverXmlReport" }
            val reportTests = testDependencies.associateWith { it.testsIn(it.project) }
            val stale = reportTests.filterValues { it.isEmpty() }.keys
            check(stale.isEmpty()) { "koverReport does not run tests through declared tasks: ${stale.map { it.path }}" }
            val measuredModules = testDependencies.map { it.project.path }.toSet()
            check(measuredModules.isNotEmpty()) { "koverReport has no enabled test tasks" }
            val skipProjects = root.gradle.extra["coverage.skippedProjects"] as Provider<*>
            val skipped = (skipProjects.get() as Set<*>).map { it.toString() }.toSet()
            val modules = root.allprojects.associateBy { it.path }
            val pending = ArrayDeque<String>()
            pending.addAll(measuredModules)
            pending.addAll(modules.values.filter { it.plugins.hasPlugin("com.android.application") }.map { it.path })
            val built = mutableSetOf<String>()
            while (pending.isNotEmpty()) {
                val path = pending.removeFirst()
                if (!built.add(path)) continue
                val module = modules.getValue(path)
                pending.addAll(
                    module.configurations
                        .filterNot { it.name.startsWith("kover", ignoreCase = true) }
                        .flatMap { configuration ->
                            configuration.allDependencies.withType<ProjectDependency>().map { it.path }
                        },
                )
            }
            val roots =
                collectedRows.groupBy { it.substringBefore('\t') }.mapValues { (_, rows) ->
                    rows
                        .map { it.split('\t') }
                        .filter { it[3] == "no" && it[4] != "-" }
                        .flatMap { it[4].split(',') }
                        .distinct()
                }
            val scope = built - skipped - ":"
            denominator.set(scope)
            measured.set(
                reportTests.values
                    .flatten()
                    .map { it.path }
                    .toSet(),
            )
            requiredTests.set(
                scope.associateWith { path ->
                    val tests =
                        modules
                            .getValue(path)
                            .tasks
                            .withType<Test>()
                            .toList()
                    // (debug removed)
                    // A separately filtered task over the same compiled suite (e.g.
                    // architecture tests) does not replace the suite's regular
                    // task: only an unfiltered (full-suite) Test task counts as
                    // the measurement for a compilation. A group that has no such
                    // task is left uncovered, identified by module + classes dir.
                    val suites = tests.groupBy { it.testClassesDirs.files }
                    suites
                        .flatMap { (classesDirs, suite) ->
                            val regular =
                                suite.filter { task ->
                                    if (!task.enabled) return@filter false
                                    val unfiltered =
                                        task.includes.isEmpty() &&
                                            task.excludes.isEmpty() &&
                                            task.filter.includePatterns.isEmpty() &&
                                            task.filter.excludePatterns.isEmpty()
                                    unfiltered || task.name.endsWith("HostTest")
                                }
                            if (regular.isNotEmpty()) {
                                regular.map { it.path }
                            } else if (suite.isNotEmpty()) {
                                listOf("$path (no unfiltered test task for $classesDirs)")
                            } else {
                                emptyList()
                            }
                        }.sorted()
                },
            )
            testRoots.set(roots)
            checkout.set(root.layout.projectDirectory)
            testSources.from(roots.values.flatten().map { root.projectDir.resolve(it) })
        }
    }
}
