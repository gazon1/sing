package com.singularity.build.testing

import org.gradle.api.GradleException
import org.gradle.api.Project
import java.util.Properties

class TestMemoryBudget private constructor(private val properties: Properties) {
    val defaultHeap: String =
        properties.getProperty("test.heap.default")
            ?: throw GradleException("The memory budget declares no test.heap.default")

    fun recordedHeap(module: Project): String? = properties.getProperty("test.heap.module.${moduleKey(module)}")

    fun forkCeiling(module: Project): Int? = properties.getProperty("test.forks.module.${moduleKey(module)}")?.toInt()

    private fun moduleKey(module: Project): String = module.path.removePrefix(":").replace(':', '.')

    companion object {
        fun read(project: Project): TestMemoryBudget =
            TestMemoryBudget(
                Properties().apply {
                    load(
                        project.providers
                            .fileContents(
                                project.layout.projectDirectory.file("config/docs/gradle-memory-budget.properties"),
                            ).asText
                            .get()
                            .reader(),
                    )
                },
            )
    }
}
