package com.singularity.todo.feature.tasks

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.logic.TaskComputed
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [TaskComputed] derived predicates.
 */
@Tag("fast")
@Epic("Tasks")
@Feature("Tasks")
class TaskComputedTest {
    private val testUserId = UserId("test-user")
    private val today = LocalDate(2026, Month.SEPTEMBER, 16)

    private fun task(
        dueDate: LocalDate? = today,
        dueTime: LocalTime? = null,
        startDate: LocalDate? = null,
        startTime: LocalTime? = null,
        endDate: LocalDate? = null,
        endTime: LocalTime? = null,
        completedAt: kotlin.time.Instant? = null,
        archivedAt: kotlin.time.Instant? = null,
    ): Task =
        Task(
            id = TaskId.generate(),
            title = "Test",
            description = null,
            priority = com.singularity.todo.feature.tasks.domain.model.TaskPriority.None,
            kind = com.singularity.todo.feature.tasks.domain.model.TaskKind.Task,
            projectId = null,
            parentTaskId = null,
            tags = emptyList(),
            dueDate = dueDate,
            dueTime = dueTime,
            startDate = startDate,
            startTime = startTime,
            endDate = endDate,
            endTime = endTime,
            accentColor = null,
            emoji = null,
            completedAt = completedAt,
            someday = false,
            archivedAt = archivedAt,
            isPinned = false,
            blockedBy = emptySet(),
            createdAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
            userId = testUserId,
        )

    // ─── hasWorkStarted ────────────────────────────────────────────────────────────

    @Test
    fun `hasWorkStarted true when no startDate and not completed`() {
        val t = task(completedAt = null, archivedAt = null)
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted false when completed`() {
        val t = task(completedAt = kotlin.time.Instant.fromEpochMilliseconds(1))
        assertFalse(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted false when trashed`() {
        val t = task(archivedAt = kotlin.time.Instant.fromEpochMilliseconds(1))
        assertFalse(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted true when today is on or after startDate`() {
        val t = task(startDate = LocalDate(2026, Month.SEPTEMBER, 10))
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted false when today is before startDate`() {
        val t = task(startDate = LocalDate(2026, Month.SEPTEMBER, 20))
        assertFalse(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted true when the deadline has passed`() {
        // The deadline is a promise, not a tombstone. A task that is late is still work to
        // do, and the row that says "late" is the one that has to be able to show it.
        val t = task(endDate = LocalDate(2026, Month.SEPTEMBER, 20))
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted true when the deadline is in the past`() {
        val t = task(endDate = LocalDate(2026, Month.SEPTEMBER, 10))
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted true when today is within startDate and before the deadline`() {
        val t =
            task(
                startDate = LocalDate(2026, Month.SEPTEMBER, 10),
                endDate = LocalDate(2026, Month.SEPTEMBER, 20),
            )
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted false when today is before startDate even with a deadline`() {
        val t =
            task(
                startDate = LocalDate(2026, Month.SEPTEMBER, 20),
                endDate = LocalDate(2026, Month.SEPTEMBER, 30),
            )
        assertFalse(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted true when the deadline passed but the work already started`() {
        val t =
            task(
                startDate = LocalDate(2026, Month.SEPTEMBER, 1),
                endDate = LocalDate(2026, Month.SEPTEMBER, 10),
            )
        assertTrue(TaskComputed.hasWorkStarted(t, today))
    }

    @Test
    fun `hasWorkStarted uses only startDate when endDate is null`() {
        // startDate in past → active
        assertTrue(TaskComputed.hasWorkStarted(task(startDate = LocalDate(2026, Month.SEPTEMBER, 10)), today))
        // startDate in future → not active
        assertFalse(TaskComputed.hasWorkStarted(task(startDate = LocalDate(2026, Month.SEPTEMBER, 20)), today))
    }

    @Test
    fun `hasWorkStarted ignores the deadline when startDate is null`() {
        // endDate in future → active
        assertTrue(TaskComputed.hasWorkStarted(task(endDate = LocalDate(2026, Month.SEPTEMBER, 20)), today))
        // endDate in past → still active: the deadline alone never closes the window
        assertTrue(TaskComputed.hasWorkStarted(task(endDate = LocalDate(2026, Month.SEPTEMBER, 10)), today))
    }
}
