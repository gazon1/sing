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
 * The colour a task inherits from its ancestor chain - as it behaves today.
 *
 * ## What this test is, and what it is not
 *
 * The rule is *which* colour is inherited - the nearest ancestor's project's
 * colour - and it says so by leaving the choice to the caller of the walk. The
 * walk itself is neutral: without a predicate it rejects every value, so the
 * answer is `null`.
 *
 * That `null` is a **known defect**, not the rule's intent: the rule promises
 * the nearest ancestor's project colour and delivers nothing. The repair is
 * tracked on its own (#3521), because repairing it is a change of the business
 * rule and this change is an ownership move - the rule moved out of `core.tree`
 * and into the tasks feature, and nothing else about it moved.
 *
 * So this test is a **characterisation**, not a correctness claim: it pins what
 * the rule answers today so that the move can be shown not to have changed it,
 * and it says out loud that the answer is wrong. A test that asserted a colour
 * the rule does not return would be a test for a rule that does not exist yet,
 * and it would fail the day the defect is repaired - which is the day it should
 * change, in the issue that owns it.
 */
@Tag("fast")
class ProjectColorCascadeTest {
    @Test
    fun `the rule still answers nothing after the move to the tasks feature`() {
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

        assertNull(
            tasks.last().cascadeProjectColor(tasks, projects),
            "the rule answers nothing today - a known defect, tracked on #3521. This " +
                "assertion pins the behaviour the move preserved, not the behaviour the " +
                "rule intends",
        )
    }
}
