package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.FakeTaskRepository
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
 * A task leaving the lists is two database writes that have to commit together — delete the
 * reminder rows and write the task row — plus an external alarm cancellation that is not part
 * of the transaction. The rule is:
 *
 * - the row deletes and the task write are one transaction: a failed write rolls the rows back
 *   and no alarm is cancelled before the commit;
 * - after the commit, the alarms are cancelled best-effort: an unconfirmed or failed
 *   cancellation is only logged, because the row is already gone and a stale alarm has nothing
 *   to deliver.
 *
 * These tests are about the policy and the ordering, on fakes. The real rollback against a
 * database is `TaskReminderCleanupAtomicityTest` in `jvmTest`; an in-memory fake has no
 * transaction to roll back.
 */
@Tag("fast")
class TaskReminderCleanupTest {
    // Matches the default ambient user of FakeReminderRepository (TestUsers.DEFAULT), so the
    // lock-held read before the transaction sees the seeded rows.
    private val userId = UserId("test-user")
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

    /** The reminders are deleted in the transaction, before the task write runs. */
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

    /** A failed row deletion keeps the task: the write does not run and no alarm is cancelled. */
    @Test
    fun `a failed row deletion keeps the task`() =
        runTest {
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1"))
                    deleteByTaskOverride = Result.failure(IllegalStateException("the store is down"))
                }
            val scheduler = FakeReminderScheduler()
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    wrote = true
                }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            assertFalse(wrote, "the task row is not written when the reminders are still there")
            assertEquals(emptyList<ReminderId>(), scheduler.cancelled, "no alarm is cancelled before the commit")
        }

    /**
     * An unconfirmed cancellation after the commit is not a reason to keep the rows.
     *
     * The platform could not confirm that the alarm is stopped, but the transaction committed
     * and the row is gone: an alarm that fires afterwards finds no row and shows nothing. The
     * deletion stays successful and the cancellation is logged.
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
            assertEquals(listOf(ReminderId("r1")), scheduler.cancelled, "the alarm is cancelled after the commit")
        }

    /** A batch cleans every task of the series, and the write happens once, in one transaction. */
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

    /**
     * A failed task write is reported and cancels no alarms.
     *
     * The row delete and the write are one transaction, and alarm cancellation is registered
     * as after-commit work that never runs when the transaction rolls back. The in-memory fake
     * has no real rollback, so it cannot show the rows being restored; the real rollback is
     * asserted in `TaskReminderCleanupAtomicityTest`. What the fake shows is the ordering: no
     * alarm is cancelled before a commit that failed.
     */
    @Test
    fun `a failed write is reported and cancels no alarms`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val scheduler = FakeReminderScheduler()
            scheduler.schedule(reminder("r1"))
            val cleanup = testReminderCleanup(scheduler, repository)

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    throw IllegalStateException("the task row could not be written")
                }

            assertTrue(result.isFailure, "the write failed: $result")
            assertEquals(
                emptyList<ReminderId>(),
                scheduler.cancelled,
                "no alarm is cancelled before the transaction commits",
            )
        }

    /**
     * The list of tasks is read inside the lock, and the tasks it names are the ones that
     * are cleaned.
     *
     * A caller that cannot know the list beforehand — the members of a series are whatever
     * the repository lists now — reads it under the same lock that holds the cleanup and the
     * write together. A list read before the lock is a list that may already be stale when the
     * lock is finally taken.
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
     * A failed alarm cancellation after the commit does not stop the remaining alarms.
     *
     * The first alarm's cancel throws an ordinary failure; the post-commit runner logs it and
     * still cancels the second alarm. The deletion stays committed: an alarm that may be left
     * armed has no row to deliver.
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
                    override suspend fun cancel(
                        id: ReminderId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        if (id == ReminderId("r1")) error("the manager stopped answering")
                        return super.cancel(id, userId)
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

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertTrue(
                wrote,
                "the task row is written: a cancellation that failed after commit does not roll it back",
            )
            assertNull(
                failing.armedFor(ReminderId("r2"), userId),
                "the alarm of the task after the failed one is stopped anyway",
            )
            assertEquals(0, repository.reminders.value.size, "the rows of every task are gone")
        }

    /**
     * A cancellation that failed after commit is not a reminder lost while the task stays.
     *
     * The defect this pins: the cleanup used to delete the rows, keep the cancellation failure,
     * and therefore not write the task — a task left in the active lists whose reminders were
     * gone. Now the alarm is cancelled only after the commit; a failure is logged, the deletion
     * stays, and a leftover alarm finds no row and shows nothing.
     */
    @Test
    fun `a cancellation that failed does not leave the task behind without its reminders`() =
        runTest {
            val repository = FakeReminderRepository().apply { seed(reminder("r1")) }
            val failing =
                object : FakeReminderScheduler() {
                    override suspend fun cancel(
                        id: ReminderId,
                        userId: UserId,
                    ): ReminderCancelOutcome = error("the manager stopped answering")
                }
            failing.schedule(reminder("r1"))
            val cleanup = testReminderCleanup(failing, repository)
            var wrote = false

            val result =
                cleanup.withRemindersRemoved(taskId, userId) {
                    wrote = true
                }

            assertTrue(result.isSuccess, "the cleanup succeeded: $result")
            assertTrue(
                wrote,
                "the task row is written: the task must not stay behind without its reminders",
            )
            assertEquals(0, repository.reminders.value.size, "the reminder rows are gone")

            // The alarm may still be armed — and it has nothing to deliver.
            val notifier = FakeNotifier(supported = true)
            val outcome =
                ReminderDelivery(
                    repository,
                    FakeTaskRepository(),
                    notifier,
                    ReminderMutationCoordinator(),
                ).fire(ReminderId("r1"), userId, 1_000L)

            assertEquals(
                ReminderDelivery.Outcome.NotFound,
                outcome,
                "the leftover alarm finds no row to deliver",
            )
            assertTrue(notifier.posts.isEmpty(), "nothing is shown for a reminder that is gone")
        }

    /**
     * A row deletion failure aborts the whole batch before the write and before cancellation.
     *
     * The batch is one transaction: it does not archive part of a series while leaving its
     * reminders in an arbitrary state. The first failure is reported, the write does not run,
     * and no alarm is cancelled. The failing fake delete leaves its own row and the later tasks
     * are not processed; a real database rolls back the deletes already issued, which
     * `TaskReminderCleanupAtomicityTest` asserts.
     */
    @Test
    fun `a failed row deletion aborts the batch before the write and the cancellation`() =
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
                listOf("r1", "r2"),
                repository.reminders.value.values
                    .map { it.id.value }
                    .sorted(),
                "the batch is atomic: no rows are left half-deleted when one delete fails",
            )
            assertEquals(emptyList<ReminderId>(), scheduler.cancelled, "no alarm is cancelled before the commit")
        }

    /** A row deletion that threw aborts the batch too, not just one that answered with failure. */
    @Test
    fun `a row deletion that threw aborts the batch before the write and the cancellation`() =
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
                listOf("r1", "r2"),
                repository.reminders.value.values
                    .map { it.id.value }
                    .sorted(),
                "a throwing delete leaves the rows together",
            )
            assertEquals(emptyList<ReminderId>(), scheduler.cancelled, "no alarm is cancelled before the commit")
        }

    /**
     * The first row failure is the one reported, and it fails fast: later tasks are not
     * processed after the transaction is known to have failed.
     *
     * The old loop attempted every member and hung later failures on the first as suppressed
     * exceptions. That partial-delete behaviour is incompatible with one transaction, which
     * rolls the whole batch back, so fail-fast replaces it.
     */
    @Test
    fun `the first row failure aborts the batch and is the one reported`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val processed = mutableListOf<TaskId>()
            val repository =
                object : FakeReminderRepository() {
                    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
                        processed += taskId
                        if (taskId == first) return Result.failure(IllegalStateException("the rows are stuck"))
                        return super.deleteByTask(taskId)
                    }
                }
            repository.seed(reminder("r1", first), reminder("r2", second))
            val cleanup = testReminderCleanup(reminderRepo = repository)

            val result = cleanup.withRemindersRemoved(listOf(first, second), userId) { }

            assertTrue(result.isFailure, "the cleanup failed: $result")
            val failure = result.exceptionOrNull()
            assertNotNull(failure, "the failure is reported")
            assertEquals(ReminderCleanupStage.Rows, (failure as ReminderCleanupFailedException).stage)
            assertEquals("the rows are stuck", failure.cause?.message, "the first failure is the reported one")
            assertEquals(listOf(first), processed, "the batch fails fast: later tasks are not processed")
        }

    /**
     * A cancellation from alarm cancellation propagates, but it arrives after the commit.
     *
     * The alarm is an external side effect cancelled after the database transaction commits, so
     * a [CancellationException] from the scheduler no longer aborts the task write: the rows and
     * the write have already committed. The after-commit runner still attempts the remaining
     * alarms, remembers the cancellation, and rethrows it once they are done, so cancellation is
     * not swallowed.
     */
    @Test
    fun `a cancellation during post-commit alarm cancellation propagates after the commit`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                }
            val scheduler =
                object : FakeReminderScheduler() {
                    override suspend fun cancel(
                        id: ReminderId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        if (id == ReminderId("r1")) throw CancellationException("the caller is gone")
                        return super.cancel(id, userId)
                    }
                }
            scheduler.schedule(reminder("r1", first))
            scheduler.schedule(reminder("r2", second))
            val cleanup = testReminderCleanup(scheduler, repository)
            var wrote = false

            assertFailsWith<CancellationException> {
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    wrote = true
                }
            }

            assertTrue(wrote, "the task write committed before post-commit alarm cancellation")
            assertEquals(0, repository.reminders.value.size, "the rows are deleted and committed")
            assertNull(
                scheduler.armedFor(ReminderId("r2"), userId),
                "the remaining alarm is still cancelled after the remembered cancellation",
            )
        }

    /**
     * A cancellation returned by the repository's answer is still a cancellation, before commit.
     *
     * The repository hands back `Result.failure(CancellationException)` for the row delete. The
     * cleanup rethrows it inside the transaction, so the transaction rolls back, the write does
     * not run, and no alarm is cancelled: the task, its rows and its alarms stay together. The
     * cancellation ends the batch and propagates.
     */
    @Test
    fun `a cancellation returned by the repository rolls back and cancels no alarms`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val repository =
                FakeReminderRepository().apply {
                    seed(reminder("r1", first), reminder("r2", second))
                    deleteByTaskOverride = Result.failure(CancellationException("the caller is gone"))
                }
            val cancelledAlarms = mutableListOf<ReminderId>()
            val scheduler =
                object : FakeReminderScheduler() {
                    override suspend fun cancel(
                        id: ReminderId,
                        userId: UserId,
                    ): ReminderCancelOutcome {
                        cancelledAlarms += id
                        return super.cancel(id, userId)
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
            assertEquals(2, repository.reminders.value.size, "the rows are still there: the transaction rolled back")
            assertEquals(
                emptyList<ReminderId>(),
                cancelledAlarms,
                "no alarm is cancelled before the transaction commits",
            )
        }
}
