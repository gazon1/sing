package com.singularity.build.testing

import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import java.io.File

/** Registers verification tasks from the root build's collected source membership. */
class TestVerification(private val root: Project, private val memoryBudget: TestMemoryBudget) {
    fun register(
        collectedRows: List<String>,
        compilations: (Project) -> List<TestCompilation>,
        androidTestSources: (Project) -> AndroidTestSources,
    ) {
        root.tasks.register<VerifyTestContract>("verifyTestMemoryBudget") {
            group = "verification"
            val problems = mutableListOf<String>()
            var taskCount = 0
            root.subprojects.forEach { module ->
                val key = module.path.removePrefix(":").replace(':', '.')
                val heap = memoryBudget.recordedHeap(module)
                val forks = memoryBudget.forkCeiling(module) ?: 1
                val testTasks = module.tasks.withType<Test>().toList()
                taskCount += testTasks.size
                val hasTestSources =
                    collectedRows.any { row ->
                        val fields = row.split('\t')
                        fields[0] == module.path && fields[3] == "no" && fields[4] != "-" &&
                            fields[4].split(',').any { path ->
                                root.projectDir.resolve(path).walkTopDown().any {
                                    it.isFile &&
                                        it.extension in setOf("kt", "java")
                                }
                            }
                    }
                if (testTasks.isNotEmpty() && hasTestSources && heap == null) {
                    problems += "${module.path}: missing test.heap.module.$key in the memory budget"
                }
                testTasks.forEach { test ->
                    val expectedHeap = heap ?: memoryBudget.defaultHeap
                    if (test.maxHeapSize != expectedHeap) {
                        problems += "${test.path}: heap ${test.maxHeapSize}, expected $expectedHeap"
                    }
                    if (test.maxParallelForks > forks) {
                        problems += "${test.path}: ${test.maxParallelForks} forks exceed budget $forks"
                    }
                }
            }
            if (taskCount == 0) problems += "The build model declares no Test tasks"
            findings.set(problems)
        }
        root.tasks.register<VerifyTestContract>("verifyTestExternalInputs") {
            group = "verification"
            val problems = mutableListOf<String>()
            var taskCount = 0
            var pathProperties = 0
            var checkedRoots = 0
            root.subprojects.forEach { module ->
                val modulePath = module.projectDir.toPath()
                module.tasks.withType<Test>().forEach { test ->
                    taskCount++
                    test.extra.properties.filterKeys { it.startsWith("externalTestPath.") }.forEach { (key, declared) ->
                        val property = key.removePrefix("externalTestPath.")
                        if (test.systemProperties[property]?.toString() != declared) {
                            problems += "${test.path}: $property overrides its declared external test input"
                        }
                    }
                    test.systemProperties.forEach { (property, raw) ->
                        val value = raw.toString()
                        val segments = value.split(File.pathSeparator).map(::File)
                        val paths = if (segments.all { it.isAbsolute }) segments else listOf(File(value))
                        // Path-valued properties use an absolute path or a list of
                        // absolute paths. URI and other scalar values are not paths.
                        val pathProperty = paths.all { it.isAbsolute }
                        if (pathProperty) pathProperties++
                        val external = pathProperty && paths.any { !it.toPath().normalize().startsWith(modulePath) }
                        if (external) checkedRoots++
                        if (external &&
                            (
                                !test.extra.has("externalTestPath.$property") ||
                                    test.extra["externalTestPath.$property"] != value
                            )
                        ) {
                            problems += "${test.path}: $property must declare its external input with externalTestPath"
                        }
                    }
                }
            }
            if (taskCount == 0) problems += "The build model declares no Test tasks"
            counts.set(mapOf("checked_roots" to checkedRoots, "path_properties" to pathProperties))
            verdictFile.set(root.layout.buildDirectory.file("test-task-model/external-inputs-verdict.json"))
            findings.set(problems)
        }
        root.tasks.register<WriteTestTaskModel>("writeTestTaskModel") {
            group = "verification"
            model.set(testTaskModel(root, collectedRows, compilations, androidTestSources))
            destination.set(root.layout.buildDirectory.file("test-task-model/model.tsv"))
        }
    }
}
