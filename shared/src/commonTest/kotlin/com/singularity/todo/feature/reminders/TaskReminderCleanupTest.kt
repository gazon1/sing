package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The cleanup that goes with a task out of the active lists.
 *
 * A task leaving the lists is three writes that have to happen together: stop the
 * alarms, delete the reminder rows, write the task row. `softDelete` writes the task row
 * and touches nothing in the reminder store, so a delete that only wrote the task row
 * left the reminders behind — armed, deliverable, and attached to a task the user can no
 * longer see.
 *
 * These tests are about the rule, not about the plumbing: an unconfirmed cancellation is
 * not a reason to keep the rows, and a failed row deletion is a reason not to write the
 * task row.
 */
@Tag("fast")
class TaskReminderCleanupTest {
    private val userId = UserId("user-1")
    private val taskId = TaskId("task-1")

    private fun reminder(
        id: String,
        task: TaskId = taskId,
    ) = Reminder(
        id = ReminderId(id),
        taskId = task,
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = -10,
        fireAt = 1_000L,
        recurringPattern = null,
    )

    /** The reminders are gone and the task row is written afterwards. */
    @Test
    fun `the reminders go before the task row is written`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val scheduler = FakeReminderScheduler()
            val cleanup = testReminderCleanup(scheduler, repository)
            var rowsWhenWritten: Int? = null

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    rowsWhenWritten = repository.reminders.value.size
                }

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertEquals(0, rowsWhenWritten, "the rows are gone before the task row is written")
            assertEquals(0, repository.reminders.value.size, "the reminder rows are gone")
        }

    /** A failed row deletion keeps the task: the rows are what make a stale alarm harmless. */
    @Test
    fun `a failed row deletion keeps the task`() =
        runTest {
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1"))
                    deleteByTaskOverride = Result.failure(IllegalStateException("the store is down"))
                }
            val cleanup = testReminderCleanup(reminderRepo = repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            assertFalse(wrote, "the task row is not written when the reminders are still there")
        }

    /**
     * An unconfirmed cancellation is not a reason to keep the rows.
     *
     * The platform could not confirm that the alarm is stopped, but the row goes anyway:
     * an alarm that fires afterwards finds no row and shows nothing. Blocking the delete
     * there would make the task undeletable for as long as the platform's scheduler is
     * unreachable — the worse outcome, because the cleanup becomes impossible rather
     * than noisy.
     */
    @Test
    fun `an unconfirmed cancellation still removes the rows`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val scheduler =
                FakeReminderScheduler(
                    cancelOutcome = ReminderCancelOutcome.Unconfirmed("the manager stopped answering"),
                )
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    wrote = true
                }

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertTrue(wrote, "the task row is written")
            assertEquals(0, repository.reminders.value.size, "the reminder rows are gone")
        }

    /** A batch cleans every task of the series, and the write happens once, at the end. */
    @Test
    fun `a batch cleans every task of the series`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                }
            val cleanup = testReminderCleanup(reminderRepo = repository)
            var writes = 0

            val result =
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    writes++
                    assertEquals(0, repository.reminders.value.size, "every row is gone before the write")
                }

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertEquals(1, writes, "the write runs once for the whole batch")
            assertEquals(0, repository.reminders.value.size, "the reminder rows are gone")
        }

    /** A failed write is the failure of the whole operation. */
    @Test
    fun `a failed write is reported`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val cleanup = testReminderCleanup(reminderRepo = repository)

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    throw IllegalStateException("the task row could not be written")
                }

            assertTrue(result.isFailure, "the write failed: $result")
            assertEquals(0, repository.reminders.value.size, "the rows are still cleaned up")
        }

    /**
     * The list of tasks is read inside the lock, and the tasks it names are the ones that
     * are cleaned.
     *
     * A caller that cannot know the list beforehand — the members of a series are whatever
     * the repository lists now — reads it under the same lock that holds the cleanup and
     * the write together. A list read before the lock is a list that may already be stale
     * when the lock is finally taken.
     */
    @Test
    fun `the tasks are resolved inside the lock and cleaned`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                }
            val cleanup = testReminderCleanup(reminderRepo = repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(userId, resolveTaskIds = { listOf(first, second) }) {
                    wrote = true
                }

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertTrue(wrote, "the write runs")
            assertEquals(0, repository.reminders.value.size, "the rows of the resolved tasks are gone")
        }

    /** A list that could not be read is a failure of the whole operation. */
    @Test
    fun `a failed resolution keeps the task`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val cleanup = testReminderCleanup(reminderRepo = repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(
                    userId,
                    resolveTaskIds = { throw IllegalStateException("the store is down") },
                ) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the resolution failed: $result")
            assertFalse(wrote, "the task row is not written when the tasks are unknown")
            assertEquals(1, repository.reminders.value.size, "the rows are still there")
        }
}
