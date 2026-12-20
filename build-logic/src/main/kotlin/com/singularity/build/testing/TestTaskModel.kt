package com.singularity.build.testing

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType
import java.io.File

/** Compilation outputs and source-set membership from the pinned Kotlin plugin. */
data class TestCompilation(val classes: Set<File>, val sourceSets: List<String>)

/** Unit and device test roots from AGP variants, keyed by their actual task name. */
data class AndroidTestSources(val unit: Map<String, Set<String>>, val device: Map<String, Set<String>>)

fun Task.testsIn(module: Project): Set<Test> {
    val pending = ArrayDeque<Task>()
    val visited = mutableSetOf<Task>()
    val tests = mutableSetOf<Test>()
    pending.add(this)
    while (pending.isNotEmpty()) {
        val task = pending.removeFirst()
        if (!visited.add(task)) continue
        if (task is Test && task.enabled) tests += task
        pending.addAll(task.taskDependencies.getDependencies(task).filter { it.project == module })
    }
    return tests
}

// Export only build-owned facts. The profile registry and historical result
// policies stay in the Python readers. Associate a Test with the compilation
// whose classes it actually executes, including separately filtered tasks.
internal fun testTaskModel(
    root: Project,
    collectedRows: List<String>,
    compilationsOf: (Project) -> List<TestCompilation>,
    androidTestSources: (Project) -> AndroidTestSources,
): String =
    buildString {
        append(
            "# task-model-v1: path, kind, enabled, reports, roots, includes, excludes, filter-in, filter-out\n",
        )
        root.allprojects.sortedBy { it.path }.forEach { module ->
            append("${module.path}\tproject\ttrue\t\t\t\t\t\t\n")
            val sourceSets = collectedRows.map { it.split('\t') }.filter { it[0] == module.path && it[3] == "no" }
            val rootsBySet = sourceSets.associate { it[2] to it[4].split(',').filter { path -> path != "-" } }
            rootsBySet.forEach { (name, roots) ->
                append("${module.path}#$name\tsource\ttrue\t\t${roots.sorted().joinToString(",")}\t\t\t\t\n")
            }
            val compilations = compilationsOf(module)
            val android = androidTestSources(module)
            val androidRoots = android.unit
            val testTasks = module.tasks.withType<Test>().toList()
            val rootsByTask =
                testTasks.associateWith { test ->
                    val classes = test.testClassesDirs.files
                    val roots =
                        compilations
                            .filter { compilation ->
                                compilation.classes
                                    .any { it in classes }
                            }.flatMap { compilation ->
                                compilation.sourceSets.flatMap { rootsBySet[it].orEmpty() }
                            }.toSet()
                    val allRoots = roots + androidRoots[test.name].orEmpty()
                    check(allRoots.isNotEmpty() || classes.isEmpty() || !test.enabled) {
                        "${test.path}: no source roots of a live compilation match the test class directories $classes"
                    }
                    allRoots
                }

            fun row(
                task: Task,
                kind: String,
                reports: Set<String>,
                roots: Set<String>,
                test: Test? = null,
            ) {
                val fields =
                    listOf(
                        task.path,
                        kind,
                        task.enabled.toString(),
                        reports.sorted().joinToString(","),
                        roots.sorted().joinToString(","),
                        test
                            ?.includes
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.excludes
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.filter
                            ?.includePatterns
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                        test
                            ?.filter
                            ?.excludePatterns
                            .orEmpty()
                            .sorted()
                            .joinToString(","),
                    )
                append(fields.joinToString("\t")).append('\n')
            }

            fun reports(test: Test) =
                if (test.reports.junitXml.required
                        .get()
                ) {
                    setOf(
                        root.projectDir
                            .toPath()
                            .relativize(
                                test.reports.junitXml.outputLocation
                                    .get()
                                    .asFile
                                    .toPath(),
                            ).toString()
                            .replace(File.separatorChar, '/'),
                    )
                } else {
                    emptySet()
                }
            testTasks.sortedBy { it.path }.forEach { test ->
                row(test, "jvm", reports(test), rootsByTask.getValue(test), test)
            }
            // AGP's test lifecycle refers to the enabled unit test tasks of its variants.
            val aggregate = module.tasks.findByName("test")
            if (aggregate != null && aggregate !is Test) {
                val children = aggregate.testsIn(module)
                row(
                    aggregate,
                    "jvm",
                    children.flatMap(::reports).toSet(),
                    children.flatMap { rootsByTask.getValue(it) }.toSet(),
                )
            }
            android.device.forEach { (name, roots) ->
                val task = module.tasks.findByName(name) ?: return@forEach
                row(task, "device", emptySet(), roots)
            }
        }
    }

abstract class WriteTestTaskModel : DefaultTask() {
    @get:Input
    abstract val model: Property<String>

    @get:OutputFile
    abstract val destination: RegularFileProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun write() {
        destination.get().asFile.apply {
            parentFile.mkdirs()
            writeText(model.get())
        }
    }
}
