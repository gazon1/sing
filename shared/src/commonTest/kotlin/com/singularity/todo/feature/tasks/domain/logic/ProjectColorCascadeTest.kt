package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Instant

@Tag("fast")
class ProjectColorCascadeTest {
    private val instant = Instant.parse("2026-01-01T00:00:00Z")

    private fun task(
        id: String,
        parentId: String? = null,
        projectId: ProjectId? = null,
    ): Task =
        Task(
            id = TaskId.fromString(id),
            title = id,
            parentTaskId = parentId?.let { TaskId.fromString(it) },
            projectId = projectId,
            createdAt = instant,
            updatedAt = instant,
            userId = UserId("test-user"),
        )

    private fun project(
        id: String,
        color: Int,
    ): Project =
        Project(
            id = ProjectId.fromString(id),
            name = id,
            color = color,
            createdAt = instant,
            updatedAt = instant,
            userId = UserId("test-user"),
        )

    @Test
    fun `the nearest ancestor with a color wins`() {
        val projects =
            listOf(
                project("p1", 1),
                project("p2", 2),
            )
        val tasks =
            listOf(
                task("root", projectId = ProjectId.fromString("p1")),
                task("middle", parentId = "root"),
                task("leaf", parentId = "middle"),
            )

        assertEquals(1, tasks.last().cascadeProjectColor(tasks, projects))
    }

    @Test
    fun `a nearer ancestor without a color falls through to the farther one`() {
        val projects = listOf(project("p1", 2))
        val tasks =
            listOf(
                task("root", projectId = ProjectId.fromString("p1")),
                task("middle", parentId = "root"),
                task("leaf", parentId = "middle"),
            )

        assertEquals(2, tasks.last().cascadeProjectColor(tasks, projects))
    }

    @Test
    fun `the task's own project is the first step`() {
        val projects =
            listOf(
                project("p1", 1),
                project("p2", 2),
            )
        val tasks =
            listOf(
                task("root", projectId = ProjectId.fromString("p1")),
                task("leaf", parentId = "root", projectId = ProjectId.fromString("p2")),
            )

        assertEquals(2, tasks.last().cascadeProjectColor(tasks, projects))
    }

    @Test
    fun `no ancestor has a color`() {
        val projects = emptyList<Project>()
        val tasks =
            listOf(
                task("root"),
                task("middle", parentId = "root"),
                task("leaf", parentId = "middle"),
            )

        assertNull(tasks.last().cascadeProjectColor(tasks, projects))
    }

    @Test
    fun `a missing parent ends the walk`() {
        val projects = emptyList<Project>()
        val tasks = listOf(task("leaf", parentId = "absent"))

        assertNull(tasks.first().cascadeProjectColor(tasks, projects))
    }

    @Test
    fun `a cycle is detected`() {
        val projects = emptyList<Project>()
        val tasks =
            listOf(
                task("a", parentId = "b"),
                task("b", parentId = "a"),
            )

        assertFailsWith<IllegalStateException> {
            tasks.first().cascadeProjectColor(tasks, projects)
        }
    }
}
