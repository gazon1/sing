package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    /**
     * A cancellation that failed for one task does not leave the tasks after it armed.
     *
     * The batch contract says every task is attempted. A series whose second member could
     * not have its alarm stopped is not a reason for the third member to keep its armed
     * alarm and its row: the cleanup that can be done is done, and the failure is reported
     * at the end.
     */
    @Test
    fun `a failed cancellation does not stop the rest of the batch`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                }
            val failing =
                object : FakeReminderScheduler() {
                    override suspend fun cancelByTask(
                        taskId: TaskId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        if (taskId == first) error("the manager stopped answering")
                        return super.cancelByTask(taskId, userId)
                    }
                }
            failing.schedule(reminder("r1", first))
            failing.schedule(reminder("r2", second))
            val cleanup = testReminderCleanup(failing, repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            assertFalse(wrote, "the task row is not written when the cleanup failed")
            val failure = result.exceptionOrNull()
            assertNotNull(failure, "the failure is reported")
            assertEquals(ReminderCleanupStage.Cancel, (failure as ReminderCleanupFailedException).stage)
            assertEquals("the manager stopped answering", failure.cause?.message)
            assertNull(
                failing.armedFor(ReminderId("r2"), userId),
                "the alarm of the task after the failed one is stopped anyway",
            )
            assertEquals(0, repository.reminders.value.size, "the rows of every task are gone")
        }

    /**
     * A failed row deletion for one task does not leave the tasks after it undeleted.
     *
     * The row is what makes a leftover alarm harmless, so the row of a task whose
     * cancellation failed is deleted anyway; and a task whose row could not be deleted
     * does not stop the rows of the tasks after it from being deleted.
     */
    @Test
    fun `a failed row deletion does not stop the rest of the batch`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                object : FakeReminderRepository() {
                    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
                        if (taskId == first) return Result.failure(IllegalStateException("the store is down"))
                        return super.deleteByTask(taskId)
                    }
                }
            repository.seed(reminder("r1", first), reminder("r2", second))
            val scheduler = FakeReminderScheduler()
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            assertFalse(wrote, "the task row is not written when the cleanup failed")
            val failure = result.exceptionOrNull()
            assertNotNull(failure, "the failure is reported")
            assertEquals(ReminderCleanupStage.Rows, (failure as ReminderCleanupFailedException).stage)
            assertEquals("the store is down", failure.cause?.message)
            assertEquals(
                listOf("r1"),
                repository.reminders.value.values
                    .map { it.id.value },
                "only the rows that could not be deleted are still there",
            )
        }

    /**
     * A row deletion that threw does not stop the rest of the batch either.
     *
     * The repository can fail in two ways: it can answer that the deletion failed, or
     * it can throw while the deletion is running. Both leave the rows of that task
     * behind, and neither may leave the tasks after it armed and undeleted.
     */
    @Test
    fun `a row deletion that threw does not stop the rest of the batch`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                object : FakeReminderRepository() {
                    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
                        if (taskId == first) error("the store is down")
                        return super.deleteByTask(taskId)
                    }
                }
            repository.seed(reminder("r1", first), reminder("r2", second))
            val cleanup = testReminderCleanup(reminderRepo = repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            assertFalse(wrote, "the task row is not written when the cleanup failed")
            val failure = result.exceptionOrNull()
            assertNotNull(failure, "the failure is reported")
            assertEquals(ReminderCleanupStage.Rows, (failure as ReminderCleanupFailedException).stage)
            assertEquals("the store is down", failure.cause?.message)
            assertEquals(
                listOf("r1"),
                repository.reminders.value.values
                    .map { it.id.value },
                "only the rows that could not be deleted are still there",
            )
        }

    /**
     * A batch that failed in several places reports the first failure and keeps the others.
     *
     * The first failure is the one that happened first, and its cause is the one that
     * explains the outcome. The failures after it are not dropped: they hang on it as
     * suppressed exceptions, so the batch says everything that went wrong.
     */
    @Test
    fun `the first failure is kept and the later ones are attached to it`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                object : FakeReminderRepository() {
                    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
                        if (taskId == first) return Result.failure(IllegalStateException("the rows are stuck"))
                        return super.deleteByTask(taskId)
                    }
                }
            repository.seed(reminder("r1", first), reminder("r2", second))
            val scheduler =
                object : FakeReminderScheduler() {
                    override suspend fun cancelByTask(
                        taskId: TaskId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        if (taskId == first) error("the manager stopped answering")
                        if (taskId == second) error("the second manager stopped answering")
                        return super.cancelByTask(taskId, userId)
                    }
                }
            val cleanup = testReminderCleanup(scheduler, repository)

            val result = cleanup.withRemindersRemoved(listOf(first, second), userId) { }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            val failure = result.exceptionOrNull()
            assertNotNull(failure, "the failure is reported")
            assertEquals(
                "the manager stopped answering",
                failure.cause?.message,
                "the first failure is the reported one",
            )
            val suppressed = failure.suppressed.map { it.message }
            assertTrue(
                suppressed.any { it?.contains("the rows are stuck") == true },
                "the failed row deletion is attached to the first failure: $suppressed",
            )
            assertTrue(
                suppressed.any { it?.contains("the second manager stopped answering") == true },
                "the later cancellation failure is attached to the first failure: $suppressed",
            )
        }

    /**
     * A cancellation is not a cleanup failure: it propagates and ends the batch there.
     *
     * The coroutine that asked for the cleanup is gone, so nobody is waiting for the
     * answer, and the tasks after the cancelled one are not cleaned: the batch was
     * abandoned, not failed.
     */
    @Test
    fun `a cancellation propagates and ends the batch`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                }
            val scheduler =
                object : FakeReminderScheduler() {
                    override suspend fun cancelByTask(
                        taskId: TaskId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        if (taskId == first) throw CancellationException("the caller is gone")
                        return super.cancelByTask(taskId, userId)
                    }
                }
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            assertFailsWith<CancellationException> {
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }
            }

            assertFalse(wrote, "the task row is not written")
            assertEquals(2, repository.reminders.value.size, "the rows are still there: the batch was abandoned")
        }

    /**
     * A cancellation that arrives inside the repository's answer is still a cancellation.
     *
     * The repository answers with a `Result` of its own, so a cancellation can reach the
     * cleanup without ever being thrown at it. The outer catch cannot see that: an
     * ordinary cleanup failure would let the batch carry on with a coroutine that nobody
     * is waiting for any more. The cancellation therefore ends the batch where it
     * happens, exactly like the thrown one.
     */
    @Test
    fun `a cancellation returned by the repository propagates and ends the batch`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                    deleteByTaskOverride = Result.failure(CancellationException("the caller is gone"))
                }
            val cancelledTasks = mutableListOf<TaskId>()
            val scheduler =
                object : FakeReminderScheduler() {
                    override suspend fun cancelByTask(
                        taskId: TaskId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        cancelledTasks += taskId
                        return super.cancelByTask(taskId, userId)
                    }
                }
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            assertFailsWith<CancellationException> {
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }
            }

            assertFalse(wrote, "the task row is not written")
            assertEquals(2, repository.reminders.value.size, "the rows are still there: the batch was abandoned")
            assertEquals(
                listOf(first),
                cancelledTasks,
                "the task after the cancelled one is not processed: $cancelledTasks",
            )
        }
}
