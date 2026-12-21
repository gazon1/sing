package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.backup.ProjectDto
import com.singularity.todo.core.backup.TaskDependencyDto
import com.singularity.todo.core.backup.TaskDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Locks the graph-algorithm contract required by #3451.
 *
 * The exact JGraphT algorithms selected by [SyntheticBackupGraphs] must be stack-safe on
 * deep graphs under the project's normal JVM stack. These tests use 50k-vertex chains and
 * late/self cycles so a regression to a recursive algorithm fails loudly with StackOverflowError.
 */
class SyntheticBackupGraphAlgorithmsTest {
    @Test
    fun `project hierarchy deep acyclic chain is validated without stack overflow`() {
        val payload = payload(projects = chainProjects(50_000))
        // Must not throw StackOverflowError and must not report a cycle.
        SyntheticBackupValidator.validate(payload)
    }

    @Test
    fun `task hierarchy deep acyclic chain is validated without stack overflow`() {
        val payload = payload(tasks = chainTasks(50_000))
        SyntheticBackupValidator.validate(payload)
    }

    @Test
    fun `task dependency deep acyclic chain is validated without stack overflow`() {
        val n = 50_000
        val tasks = tasks(n)
        val deps =
            (1 until n).map { i ->
                TaskDependencyDto(taskId = taskId(i), dependsOnTaskId = taskId(i - 1), verb = "BLOCKS")
            }
        val payload = payload(tasks = tasks, taskDependencies = deps)
        SyntheticBackupValidator.validate(payload)
    }

    @Test
    fun `task dependency late cycle is detected without stack overflow`() {
        val n = 50_000
        val tasks = tasks(n)
        val deps = ArrayList<TaskDependencyDto>(n)
        for (i in 1 until n) {
            deps += TaskDependencyDto(taskId = taskId(i), dependsOnTaskId = taskId(i - 1), verb = "BLOCKS")
        }
        // late cycle: last depends on first, closing a big cycle
        deps += TaskDependencyDto(taskId = taskId(0), dependsOnTaskId = taskId(n - 1), verb = "BLOCKS")
        val payload = payload(tasks = tasks, taskDependencies = deps)
        val ex = assertFailsWith<IllegalStateException> { SyntheticBackupValidator.validate(payload) }
        assertTrue(ex.message!!.contains("task dependency cycle detected at"), ex.message)
    }

    @Test
    fun `project hierarchy cycle is detected with domain-specific diagnostic`() {
        val projects =
            listOf(
                project(id = "p1", parentId = "p2"),
                project(id = "p2", parentId = "p1"),
            )
        val ex =
            assertFailsWith<IllegalStateException> { SyntheticBackupValidator.validate(payload(projects = projects)) }
        assertTrue(ex.message!!.contains("project hierarchy cycle detected at"), ex.message)
    }

    @Test
    fun `task hierarchy cycle is detected with domain-specific diagnostic`() {
        val tasks =
            listOf(
                task(id = "t1", parentTaskId = "t2"),
                task(id = "t2", parentTaskId = "t1"),
            )
        val ex = assertFailsWith<IllegalStateException> { SyntheticBackupValidator.validate(payload(tasks = tasks)) }
        assertTrue(ex.message!!.contains("task hierarchy cycle detected at"), ex.message)
    }

    @Test
    fun `disconnected components report only the cyclic one`() {
        val tasks = tasks(4)
        val deps =
            listOf(
                // acyclic component
                TaskDependencyDto(taskId = taskId(1), dependsOnTaskId = taskId(0), verb = "BLOCKS"),
                // cyclic component
                TaskDependencyDto(taskId = taskId(2), dependsOnTaskId = taskId(3), verb = "BLOCKS"),
                TaskDependencyDto(taskId = taskId(3), dependsOnTaskId = taskId(2), verb = "BLOCKS"),
            )
        val ex =
            assertFailsWith<IllegalStateException> {
                SyntheticBackupValidator.validate(payload(tasks = tasks, taskDependencies = deps))
            }
        assertTrue(ex.message!!.contains("task dependency cycle detected at"), ex.message)
        // Diagnostic identifies a vertex from the cyclic component (t2 or t3), not the acyclic one.
        val reported = ex.message!!.substringAfter("detected at ").trim()
        assertTrue(reported == taskId(2) || reported == taskId(3), "reported=$reported")
    }

    @Test
    fun `self-loop is reported by reference validation before graph cycle check`() {
        val tasks = tasks(2)
        val deps = listOf(TaskDependencyDto(taskId = taskId(0), dependsOnTaskId = taskId(0), verb = "BLOCKS"))
        val ex =
            assertFailsWith<IllegalArgumentException> {
                SyntheticBackupValidator.validate(payload(tasks = tasks, taskDependencies = deps))
            }
        assertTrue(ex.message!!.contains("self-loop"), ex.message)
    }

    @Test
    fun `graph adapter detects self-loop as cycle vertex`() {
        val graph =
            SyntheticBackupGraphs.taskHierarchyGraph(
                payload(tasks = listOf(task(id = "t1", parentTaskId = "t1"))),
            )
        assertEquals("t1", SyntheticBackupGraphs.findCycleVertex(graph))
        assertEquals(setOf("t1"), SyntheticBackupGraphs.cycleVertices(graph))
    }

    @Test
    fun `edge direction is child to parent for hierarchies and task to dependsOn for dependencies`() {
        val projectPayload =
            payload(
                projects = listOf(project(id = "child", parentId = "root"), project(id = "root", parentId = null)),
            )
        val projectGraph = SyntheticBackupGraphs.projectHierarchyGraph(projectPayload)
        assertTrue(projectGraph.containsEdge("child", "root"))
        assertFalse(projectGraph.containsEdge("root", "child"))

        val taskPayload =
            payload(
                tasks = listOf(task(id = "child", parentTaskId = "root"), task(id = "root", parentTaskId = null)),
            )
        val taskGraph = SyntheticBackupGraphs.taskHierarchyGraph(taskPayload)
        assertTrue(taskGraph.containsEdge("child", "root"))
        assertFalse(taskGraph.containsEdge("root", "child"))

        val depPayload =
            payload(
                tasks = listOf(task(id = "t1"), task(id = "t2")),
                taskDependencies = listOf(TaskDependencyDto(taskId = "t1", dependsOnTaskId = "t2", verb = "BLOCKS")),
            )
        val depGraph = SyntheticBackupGraphs.taskDependencyGraph(depPayload)
        assertTrue(depGraph.containsEdge("t1", "t2"))
        assertFalse(depGraph.containsEdge("t2", "t1"))
    }

    @Test
    fun `missing reference edges are ignored by graph adapter but caught by validator`() {
        val depPayload =
            payload(
                tasks = listOf(task(id = "t1")),
                taskDependencies =
                    listOf(
                        TaskDependencyDto(taskId = "t1", dependsOnTaskId = "missing", verb = "BLOCKS"),
                    ),
            )
        val depGraph = SyntheticBackupGraphs.taskDependencyGraph(depPayload)
        assertEquals(1, depGraph.vertexSet().size)
        assertEquals(0, depGraph.edgeSet().size)
        val ex = assertFailsWith<IllegalArgumentException> { SyntheticBackupValidator.validate(depPayload) }
        assertTrue(ex.message!!.contains("missing dependsOnTaskId"), ex.message)
    }

    @Test
    fun `acyclic graph reports no cycle vertex`() {
        val graph = SyntheticBackupGraphs.taskHierarchyGraph(payload(tasks = chainTasks(10)))
        assertNull(SyntheticBackupGraphs.findCycleVertex(graph))
        assertTrue(SyntheticBackupGraphs.cycleVertices(graph).isEmpty())
    }

    @Test
    fun `cycle vertex pick is deterministic across disconnected cycles`() {
        val graph =
            SyntheticBackupGraphs.taskDependencyGraph(
                payload(
                    tasks = tasks(4),
                    taskDependencies =
                        listOf(
                            TaskDependencyDto(taskId = taskId(1), dependsOnTaskId = taskId(0), verb = "BLOCKS"),
                            TaskDependencyDto(taskId = taskId(0), dependsOnTaskId = taskId(1), verb = "BLOCKS"),
                            TaskDependencyDto(taskId = taskId(3), dependsOnTaskId = taskId(2), verb = "BLOCKS"),
                            TaskDependencyDto(taskId = taskId(2), dependsOnTaskId = taskId(3), verb = "BLOCKS"),
                        ),
                ),
            )
        assertEquals(setOf(taskId(0), taskId(1), taskId(2), taskId(3)), SyntheticBackupGraphs.cycleVertices(graph))
        assertEquals(taskId(0), SyntheticBackupGraphs.findCycleVertex(graph))
    }

    private fun payload(
        projects: List<ProjectDto> = emptyList(),
        tasks: List<TaskDto> = emptyList(),
        taskDependencies: List<TaskDependencyDto> = emptyList(),
    ): BackupPayload =
        BackupPayload(
            schemaVersion = com.singularity.todo.core.backup.BackupFormat.json_schema_version,
            tasks = tasks,
            projects = projects,
            taskDependencies = taskDependencies,
        )

    private fun chainProjects(n: Int): List<ProjectDto> =
        List(n) { i ->
            project(
                id = "p$i",
                parentId = if (i == 0) null else "p${i - 1}",
            )
        }

    private fun chainTasks(n: Int): List<TaskDto> =
        List(n) { i ->
            task(
                id = taskId(i),
                parentTaskId = if (i == 0) null else taskId(i - 1),
            )
        }

    private fun tasks(n: Int): List<TaskDto> = List(n) { i -> task(id = taskId(i)) }

    private fun taskId(i: Int): String = "t$i"

    private fun project(
        id: String,
        parentId: String? = null,
    ): ProjectDto =
        ProjectDto(
            id = id,
            name = id,
            color = 0,
            description = "",
            createdAt = 0L,
            updatedAt = 0L,
            parentId = parentId,
            sortOrder = 0,
        )

    private fun task(
        id: String,
        parentTaskId: String? = null,
    ): TaskDto =
        TaskDto(
            id = id,
            title = id,
            description = "",
            priority = "none",
            kind = "task",
            projectId = null,
            parentTaskId = parentTaskId,
            sortOrder = 0,
            dueDate = null,
            dueTime = null,
            completedAt = null,
            workflowState = "open",
            createdAt = 0L,
            updatedAt = 0L,
        )
}
