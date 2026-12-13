package com.singularity.todo.feature.tasks

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.logic.TaskComputed
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a deadline means, and what it does not do.
 *
 * The field carries one meaning: the bound by which the work has to be done. The rule
 * that reads it is [TaskComputed.isDeadlineOverdue], and the table below is the whole
 * contract:
 *
 * | the deadline | the task is late |
 * |---|---|
 * | in the future | no |
 * | today | no |
 * | in the past | yes |
 * | absent | no |
 * | in the past, task finished | no |
 *
 * A deadline that has passed never finishes the task and never removes it from the
 * lists. That was the defect: the active-window rule read the field as the *end* of
 * the window, so the task the «Просрочен» row was pointing at was the very task the
 * window rule had removed.
 *
 * The rule that decides what a list shows is [TaskComputed.isOverdue], and it reads the
 * **due date**. The two rules are separate questions with separate owners, and the
 * tests below keep them apart: a task may be late for its deadline while its due date
 * is still ahead, and a task may be overdue on its due date while its deadline is
 * still open.
 */
@Tag("fast")
class TaskDeadlineSemanticsTest {
    private val today: LocalDate = LocalDate(2026, Month.SEPTEMBER, 16)
    private val yesterday: LocalDate = LocalDate(2026, Month.SEPTEMBER, 15)
    private val tomorrow: LocalDate = LocalDate(2026, Month.SEPTEMBER, 17)
    private val userId = UserId("test-user")

    private fun task(
        dueDate: LocalDate? = today,
        endDate: LocalDate? = null,
        completedAt: kotlin.time.Instant? = null,
        archivedAt: kotlin.time.Instant? = null,
    ): Task =
        Task(
            // A fixed id: the rules under test do not read it, and a generated one
            // would make every run of this file a different set of tasks.
            id = TaskId("deadline-task"),
            title = "Test",
            description = null,
            priority = TaskPriority.None,
            kind = TaskKind.Task,
            projectId = null,
            parentTaskId = null,
            tags = emptyList(),
            dueDate = dueDate,
            dueTime = null,
            startDate = null,
            startTime = null,
            endDate = endDate,
            endTime = null,
            accentColor = null,
            emoji = null,
            completedAt = completedAt,
            someday = false,
            archivedAt = archivedAt,
            isPinned = false,
            blockedBy = emptySet(),
            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            userId = userId,
        )

    // ─── The deadline rule ───────────────────────────────────────────────────────

    @Test
    fun `a deadline in the future is not late`() {
        assertFalse(TaskComputed.isDeadlineOverdue(tomorrow, today, isCompleted = false))
    }

    @Test
    fun `a deadline today is not late`() {
        assertFalse(TaskComputed.isDeadlineOverdue(today, today, isCompleted = false))
    }

    @Test
    fun `a deadline in the past is late`() {
        assertTrue(TaskComputed.isDeadlineOverdue(yesterday, today, isCompleted = false))
    }

    @Test
    fun `a task without a deadline is not late`() {
        assertFalse(TaskComputed.isDeadlineOverdue(null, today, isCompleted = false))
    }

    @Test
    fun `a finished task is never late for its deadline`() {
        assertFalse(
            TaskComputed.isDeadlineOverdue(yesterday, today, isCompleted = true),
            "finished work cannot be late for a deadline",
        )
    }

    @Test
    fun `a passed deadline leaves the task unfinished and ready`() {
        // A deadline is a promise, not a tombstone: it can be broken, and a broken
        // promise is still work to do.
        val t = task(endDate = yesterday)

        assertFalse(t.isCompleted, "a passed deadline does not finish the task")
        assertFalse(t.isTrashed, "a passed deadline does not trash the task")
        assertTrue(TaskComputed.isReady(t), "a task with a passed deadline is still work to do")
    }

    // ─── The deadline and the due date are two questions ────────────────────────

    @Test
    fun `a passed deadline does not make the task overdue`() {
        // The due date is ahead: the list shows the task as ordinary work, and the
        // deadline says the promise is already broken. Two facts, two rules.
        val t = task(dueDate = tomorrow, endDate = yesterday)

        assertTrue(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
        assertFalse(
            TaskComputed.isOverdue(t, today),
            "the overdue rule reads the due date, not the deadline",
        )
    }

    @Test
    fun `a passed due date does not make the deadline late`() {
        // The mirror image: the task is overdue on its due date, and the deadline is
        // still open.
        val t = task(dueDate = yesterday, endDate = tomorrow)

        assertTrue(TaskComputed.isOverdue(t, today))
        assertFalse(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
    }
}
