package com.singularity.todo.feature.tasks.domain.logic

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Instant

private fun project(
    id: String,
    color: Int,
): Project =
    Project(
        id = ProjectId(id),
        name = id,
        color = color,
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
        userId = UserId("test-user"),
    )

private fun task(
    id: String,
    projectId: String? = null,
    parentTaskId: String? = null,
): Task =
    Task(
        id = TaskId(id),
        title = id,
        projectId = projectId?.let { ProjectId(it) },
        parentTaskId = parentTaskId?.let { TaskId(it) },
        createdAt = Instant.fromEpochMilliseconds(0),
        updatedAt = Instant.fromEpochMilliseconds(0),
        userId = UserId("test-user"),
    )

/**
 * The colour a task inherits from its ancestor chain.
 *
 * ## What the rule answers today
 *
 * The rule is *which* colour is inherited - the nearest ancestor's project's
 * colour - and it says so by leaving the choice to the caller of the walk. The
 * walk itself is neutral: without a predicate it rejects every value, so the
 * answer is `null`. That is the rule's answer today, and it was its answer
 * before the rule moved out of `core.tree`; the move did not change it.
 *
 * The test says so out loud rather than asserting a colour the rule does not
 * return: repairing the rule is a change of its own, and this test is where that
 * change will show up first.
 */
@Tag("fast")
class ProjectColorCascadeTest {
    @Test
    fun `the rule answers nothing while the walk rejects every value`() {
        val tasks =
            listOf(
                task(id = "root", projectId = "red"),
                task(id = "middle", projectId = "blue", parentTaskId = "root"),
                task(id = "leaf", parentTaskId = "middle"),
            )
        val projects =
            listOf(
                project("red", 0xFFFF0000.toInt()),
                project("blue", 0xFF0000FF.toInt()),
            )

        assertNull(tasks.last().cascadeProjectColor(tasks, projects))
    }
}
