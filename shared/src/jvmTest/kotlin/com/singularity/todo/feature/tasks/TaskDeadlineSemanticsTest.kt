package com.singularity.todo.feature.tasks

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.agenda.domain.logic.AgendaEvaluator
import com.singularity.todo.feature.agenda.domain.model.RelativeBucket
import com.singularity.todo.feature.agenda.domain.model.Selector
import com.singularity.todo.feature.agenda.domain.model.agenda
import com.singularity.todo.feature.tasks.domain.logic.TaskComputed
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a deadline means, and what it does not do.
 *
 * The field carries one meaning: the bound by which the work has to be done. The two
 * rules that read it are separate, and the table below is the whole contract:
 *
 * | the deadline | the task is active | the task is late |
 * |---|---|---|
 * | in the future | yes | no |
 * | today | yes | no |
 * | in the past | yes | yes |
 * | absent | yes | no |
 *
 * A deadline that has passed never takes the task out of the lists. That was the defect:
 * the active-window rule read the field as the *end* of the window, so the task the
 * «Просрочен» row was pointing at was the very task the window rule had removed.
 */
@Tag("fast")
class TaskDeadlineSemanticsTest {
    private val today: LocalDate = LocalDate(2026, Month.SEPTEMBER, 16)
    private val yesterday: LocalDate = LocalDate(2026, Month.SEPTEMBER, 15)
    private val tomorrow: LocalDate = LocalDate(2026, Month.SEPTEMBER, 17)
    private val userId = UserId("test-user")

    private fun task(
        dueDate: LocalDate? = today,
        startDate: LocalDate? = null,
        endDate: LocalDate? = null,
        completedAt: kotlin.time.Instant? = null,
        archivedAt: kotlin.time.Instant? = null,
    ): Task =
        Task(
            id = TaskId.generate(),
            title = "Test",
            description = null,
            priority = TaskPriority.None,
            kind = TaskKind.Task,
            projectId = null,
            parentTaskId = null,
            tags = emptyList(),
            dueDate = dueDate,
            dueTime = null,
            startDate = startDate,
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

    // ─── The table ──────────────────────────────────────────────────────────────

    @Test
    fun `a deadline in the future leaves the task active and not late`() {
        val t = task(endDate = tomorrow)

        assertTrue(TaskComputed.hasWorkStarted(t, today), "a future deadline never hides a task")
        assertFalse(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
    }

    @Test
    fun `a deadline today leaves the task active and not late`() {
        val t = task(endDate = today)

        assertTrue(TaskComputed.hasWorkStarted(t, today))
        assertFalse(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
    }

    @Test
    fun `a deadline in the past leaves the task active but late`() {
        val t = task(endDate = yesterday)

        assertTrue(
            TaskComputed.hasWorkStarted(t, today),
            "a broken promise is still work to do",
        )
        assertTrue(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
    }

    @Test
    fun `a task without a deadline is active and not late`() {
        val t = task(endDate = null)

        assertTrue(TaskComputed.hasWorkStarted(t, today))
        assertFalse(TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = false))
    }

    @Test
    fun `a future start date keeps the task out until the work begins`() {
        val t = task(startDate = tomorrow, endDate = tomorrow)

        assertFalse(TaskComputed.hasWorkStarted(t, today), "work that has not started is not active")
    }

    @Test
    fun `a finished task is neither active nor late`() {
        val t = task(endDate = yesterday, completedAt = kotlin.time.Instant.fromEpochMilliseconds(1))

        assertFalse(TaskComputed.hasWorkStarted(t, today))
        assertFalse(
            TaskComputed.isDeadlineOverdue(t.endDate, today, isCompleted = true),
            "finished work cannot be late for a deadline",
        )
    }

    @Test
    fun `a trashed task is not active`() {
        val t = task(endDate = yesterday, archivedAt = kotlin.time.Instant.fromEpochMilliseconds(1))

        assertFalse(TaskComputed.hasWorkStarted(t, today))
    }

    // ─── The user-visible consequence ───────────────────────────────────────────

    @Test
    fun `a task whose deadline has passed is still in the agenda`() {
        // The list is where a late task has to be found: a task the app knows is late and
        // then cannot show anywhere is worse than a task that is never late.
        val late = task(dueDate = yesterday, endDate = yesterday)
        val definition =
            agenda("Today") {
                section("Overdue") {
                    selector = Selector.DateBucket(RelativeBucket.Overdue)
                }
            }

        val sections =
            AgendaEvaluator.evaluate(
                tasks = listOf(late),
                definition = definition,
                today = today,
                now = kotlin.time.Instant.fromEpochMilliseconds(0),
            )

        assertEquals(
            1,
            sections.sumOf { it.tasks.size },
            "a task with a passed deadline must still be shown",
        )
    }
}
