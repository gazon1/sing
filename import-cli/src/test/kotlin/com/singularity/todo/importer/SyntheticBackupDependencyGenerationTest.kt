package com.singularity.todo.importer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SyntheticBackupDependencyGenerationTest {
    @Test
    fun `dependencies are acyclic unique non-self and match requested edge count`() {
        val params =
            SyntheticBackupGenerator
                .defaultParams(GenerateProfile.TASKS_1K, seed = 42L)
                .copy(dependencyDensity = 0.4)
        val payload = SyntheticBackupGenerator.generate(params).payload

        val deps = payload.taskDependencies
        assertEquals(deps.size, deps.toSet().size, "dependency rows must be unique")
        assertTrue(deps.isNotEmpty())

        val pairs = deps.map { it.taskId to it.dependsOnTaskId }
        assertEquals(pairs.size, pairs.toSet().size, "task/dependency pairs must be unique")
        assertTrue(deps.none { it.taskId == it.dependsOnTaskId }, "no self loops")

        // Acyclic by construction and by validator.
        SyntheticBackupValidator.validate(payload)

        // Edge count contract: density is relative to task count.
        val expected = (params.tasks * params.dependencyDensity).toInt()
        assertEquals(expected, deps.size)
    }

    @Test
    fun `dependency generation is deterministic for same seed and params`() {
        val params =
            SyntheticBackupGenerator
                .defaultParams(GenerateProfile.TASKS_1K, seed = 7L)
                .copy(dependencyDensity = 0.3)
        val a = SyntheticBackupGenerator.generate(params).payload.taskDependencies
        val b = SyntheticBackupGenerator.generate(params).payload.taskDependencies
        assertEquals(a, b)
    }

    @Test
    fun `impossible dependency density fails explicitly`() {
        // 3 tasks => max possible DAG edges = 3 (3*2/2). density 2.0 would request 6.
        val params =
            GenerateParams(
                seed = 1L,
                profile = null,
                tasks = 3,
                projects = 0,
                taskHierarchyDepth = 1,
                subtaskShare = 0.0,
                tags = 0,
                dependencyDensity = 2.0, // impossible: would request 6 but only 3 possible
                notes = 0,
                checklistItems = 0,
            )
        // validate() allows density 0..1 but the actual impossibility is edge count > possible.
        // density 2.0 is out of 0..1 range so validate() rejects it.
        val ex =
            assertFailsWith<IllegalArgumentException> {
                SyntheticBackupGenerator.generate(params)
            }
        assertTrue(ex.message!!.contains("dependencyDensity") || ex.message!!.contains("edges"), ex.message)
    }

    @Test
    fun `impossible edge count within density range fails explicitly`() {
        // density 1.0, 2 tasks => requests 2 edges but only 1 possible.
        val params =
            GenerateParams(
                seed = 1L,
                profile = null,
                tasks = 2,
                projects = 0,
                taskHierarchyDepth = 1,
                subtaskShare = 0.0,
                tags = 0,
                dependencyDensity = 1.0,
                notes = 0,
                checklistItems = 0,
            )
        val ex =
            assertFailsWith<IllegalArgumentException> {
                SyntheticBackupGenerator.generate(params)
            }
        assertTrue(ex.message!!.contains("only 1 unique DAG edges are possible"), ex.message)
    }

    @Test
    fun `single task with positive dependency density fails explicitly`() {
        // 1 task => possible DAG edges = 0, but density 1.0 requests 1.
        val params =
            GenerateParams(
                seed = 1L,
                profile = null,
                tasks = 1,
                projects = 0,
                taskHierarchyDepth = 1,
                subtaskShare = 0.0,
                tags = 0,
                dependencyDensity = 1.0,
                notes = 0,
                checklistItems = 0,
            )
        val ex =
            assertFailsWith<IllegalArgumentException> {
                SyntheticBackupGenerator.generate(params)
            }
        assertTrue(ex.message!!.contains("only 0 unique DAG edges are possible"), ex.message)
    }

    @Test
    fun `dependency orientation is later index to earlier index`() {
        val params =
            GenerateParams(
                seed = 99L,
                profile = null,
                tasks = 20,
                projects = 0,
                taskHierarchyDepth = 1,
                subtaskShare = 0.0,
                tags = 0,
                dependencyDensity = 0.5,
                notes = 0,
                checklistItems = 0,
            )
        val payload = SyntheticBackupGenerator.generate(params).payload
        val indexById = payload.tasks.mapIndexed { i, t -> t.id to i }.toMap()
        payload.taskDependencies.forEach { dep ->
            val from = indexById.getValue(dep.taskId)
            val to = indexById.getValue(dep.dependsOnTaskId)
            assertTrue(from > to, "expected later->earlier, got $from->$to for $dep")
        }
    }

    @Test
    fun `generated dependencies have stable sorted order`() {
        val params =
            SyntheticBackupGenerator
                .defaultParams(GenerateProfile.TASKS_1K, seed = 123L)
                .copy(dependencyDensity = 0.2)
        val deps = SyntheticBackupGenerator.generate(params).payload.taskDependencies
        val ids =
            SyntheticBackupGenerator
                .generate(params)
                .payload.tasks
                .map { it.id }
        val indexById = ids.withIndex().associate { (i, id) -> id to i }
        val sorted =
            deps.sortedWith(
                compareBy({ indexById.getValue(it.taskId) }, { indexById.getValue(it.dependsOnTaskId) }),
            )
        assertEquals(sorted, deps)
    }
}
