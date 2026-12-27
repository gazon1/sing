package com.singularity.todo.feature.agenda.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.CrossProcessReminderLock
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.reminders.TaskReminderCleanup
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.usecase.MergeTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskReopenUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeDateGroupingSettingsRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.FakeSettingsRepository
import com.singularity.todo.test.fakes.FakeTaskMutationsUseCase
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TEST_TZ
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The agenda's delete, and the reminders that go with it.
 *
 * The delete of a task is three writes that have to happen together: stop the alarms,
 * delete the reminder rows, write the task row. The rule that decides what may fail —
 * and the lock that keeps the three writes together — belongs to
 * [TaskReminderCleanup], so these tests are about the delegation: the agenda uses the
 * shared cleanup, and the shared lock is held for the cleanup *and* the write.
 */
@Tag("fast")
class AgendaTaskDeletionTest {
    private val taskRepo = FakeTaskRepository()
    private val reminderRepo = FakeReminderRepository()
    private val coordinator = ReminderMutationCoordinator()
    private val currentUser = FakeProfileAwareCurrentUser()
    private val projects = FakeProjectsRepository()
    private val settings = FakeSettingsRepository()

    /** How many times the shared cross-process lock was taken. */
    private class CountingLock : CrossProcessReminderLock {
        var acquisitions: Int = 0
            private set

        override suspend fun <T> withLock(block: suspend () -> T): T {
            acquisitions++
            return block()
        }
    }

    private fun deps(
        scheduler: ReminderScheduler = FakeReminderScheduler(),
        cleanup: TaskReminderCleanup =
            TaskReminderCleanup(
                scheduler = scheduler,
                reminderRepo = reminderRepo,
                unitOfWork =
                    com.singularity.todo.test.fakes
                        .FakeUnitOfWork(),
                coordinator = coordinator,
            ),
    ) = AgendaDeps(
        taskRepo = taskRepo,
        clock = FakeClock(),
        timeZone = TEST_TZ,
        logger = Logger,
        draftStore = FakeDraftStore(),
        reminderCleanup = cleanup,
        currentUser = currentUser,
        taskMutations = FakeTaskMutationsUseCase(taskRepo),
        completion = TaskReopenUseCase(taskRepo, projects, FakeClock()),
        mergeSeries = MergeTaskSeriesUseCase(taskRepo),
        workScheduleSettings = settings.workSchedule,
        greetingSettings = settings.greeting,
        dateGrouping = FakeDateGroupingSettingsRepository(),
        projectsRepository = projects,
        sharePort =
            com.singularity.todo.test.fakes
                .FakeSharePort(),
    )

    private fun task(id: String) =
        Task(
            id = TaskId(id),
            title = "Doomed $id",
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
            userId = UserId("test-user"),
        )

    private fun reminder(
        id: String,
        taskId: String,
    ) = Reminder(
        id = ReminderId(id),
        taskId = TaskId(taskId),
        userId = UserId("test-user"),
        type = ReminderType.Gentle,
        offsetMinutes = 10,
        fireAt = 1_700_000_000_000,
        recurringPattern = null,
    )

    /** The reminders go with the task, and the alarm is stopped on the way out. */
    @Test
    fun `the delete removes the reminders and stops the alarm`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            val cancelled = mutableListOf<ReminderId>()
            val deletion = AgendaTaskDeletion(deps(scheduler = recordingScheduler(cancelled)))

            val outcome = deletion.delete(TaskId("t1"))

            assertIs<AgendaDeleteOutcome.Deleted>(outcome, "the delete succeeded: $outcome")
            assertEquals(listOf(ReminderId("r1")), cancelled, "the alarm of the deleted task is stopped")
            assertTrue(reminderRepo.reminders.value.isEmpty(), "the reminder rows go with the task")
        }

    /**
     * The cleanup and the write are one critical section of the shared lock.
     *
     * A reminder written for a task that is on its way out would outlive the task, so
     * the delete holds the shared lock from the cleanup until the task row is written.
     * The test pauses the write — the repository's write hook is the point where the
     * rows are already gone — and asks a competing owner of the same lock whether it
     * can get in. It cannot: the delete still holds it.
     */
    @Test
    fun `a competing reminder mutation cannot slip in between the cleanup and the delete`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            val pausing = PausingReminderRepository()
            pausing.seed(reminder("r1", "t1"))
            val deletion =
                AgendaTaskDeletion(
                    deps(
                        cleanup =
                            TaskReminderCleanup(
                                scheduler = FakeReminderScheduler(),
                                reminderRepo = pausing,
                                unitOfWork =
                                    com.singularity.todo.test.fakes
                                        .FakeUnitOfWork(),
                                coordinator = coordinator,
                            ),
                    ),
                )

            val deleting = launch { deletion.delete(TaskId("t1")) }
            pausing.rowsDeleted.await()

            var competitorEntered = false
            val competitor =
                launch {
                    coordinator.mutate { competitorEntered = true }
                }
            runCurrent()

            assertFalse(
                competitorEntered,
                "the shared lock must be held for the cleanup and the write together",
            )
            assertTrue(
                pausing.reminders.value.isEmpty(),
                "the rows are already gone while the task row is still being written",
            )

            pausing.release.complete(Unit)
            deleting.join()
            competitor.join()
            assertTrue(competitorEntered, "the lock is free once the delete is done")
        }

    /**
     * A batch takes the lock once, not once per task.
     *
     * The coordinator is not reentrant, and a lock per task would leave a window in
     * which a reminder for a task that is still active could be created between the
     * cleanup and the delete.
     */
    @Test
    fun `a bulk delete takes the shared lock once for the whole batch`() =
        runTest {
            taskRepo.seed(task("t1"), task("t2"), task("t3"))
            reminderRepo.seed(reminder("r1", "t1"), reminder("r2", "t2"), reminder("r3", "t3"))
            val lock = CountingLock()
            val deletion =
                AgendaTaskDeletion(
                    deps(
                        cleanup =
                            TaskReminderCleanup(
                                scheduler = FakeReminderScheduler(),
                                reminderRepo = reminderRepo,
                                unitOfWork =
                                    com.singularity.todo.test.fakes
                                        .FakeUnitOfWork(),
                                coordinator = ReminderMutationCoordinator(lock),
                            ),
                    ),
                )

            val outcome = deletion.bulkDelete(listOf(TaskId("t1"), TaskId("t2"), TaskId("t3")))

            assertIs<AgendaDeleteOutcome.Deleted>(outcome, "the delete succeeded: $outcome")
            assertEquals(1, lock.acquisitions, "the batch takes the lock once")
            assertTrue(reminderRepo.reminders.value.isEmpty(), "every reminder row goes with its task")
        }

    /**
     * A cleanup that failed keeps the task: the rows are what make a leftover alarm
     * harmless, so the task stays where the user can try again.
     */
    @Test
    fun `a failed row deletion keeps the task`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            reminderRepo.deleteByTaskOverride = Result.failure(IllegalStateException("disk full"))
            val deletion = AgendaTaskDeletion(deps())

            val outcome = deletion.delete(TaskId("t1"))

            val failed = assertIs<AgendaDeleteOutcome.Failed>(outcome, "the delete failed: $outcome")
            assertEquals("agenda.reminder_cleanup_failed", failed.label, "the failure is grouped by its cause")
            assertTrue(taskRepo.exists(TaskId("t1")), "the task survives a cleanup that failed")
        }

    /** A write that failed is reported as the write's own failure. */
    @Test
    fun `a failed task write is reported as the write's failure`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            taskRepo.softDeleteOverride = Result.failure(IllegalStateException("conflict"))
            val deletion = AgendaTaskDeletion(deps())

            val outcome = deletion.delete(TaskId("t1"))

            val failed = assertIs<AgendaDeleteOutcome.Failed>(outcome, "the delete failed: $outcome")
            assertEquals("agenda.soft_delete_failed", failed.label, "the failure is grouped by its cause")
            assertEquals("conflict", failed.error.message, "the failure is the write's own failure")
            assertTrue(
                reminderRepo.reminders.value.isEmpty(),
                "the cleanup went through before the write that failed",
            )
            assertTrue(
                taskRepo.exists(TaskId("t1")),
                "the task stays: the reminders are gone, the task is not",
            )
        }

    /**
     * A bulk write that failed is reported as the write's own failure.
     *
     * The cleanup goes first — the rows are gone — and the write that follows fails:
     * the tasks stay where the user can see them, without the reminders they had.
     */
    @Test
    fun `a failed bulk write is reported as the write's failure`() =
        runTest {
            taskRepo.seed(task("t1"), task("t2"))
            reminderRepo.seed(reminder("r1", "t1"), reminder("r2", "t2"))
            taskRepo.softDeleteOverride = Result.failure(IllegalStateException("conflict"))
            val deletion = AgendaTaskDeletion(deps())

            val outcome = deletion.bulkDelete(listOf(TaskId("t1"), TaskId("t2")))

            val failed = assertIs<AgendaDeleteOutcome.Failed>(outcome, "the delete failed: $outcome")
            assertEquals("agenda.bulk_delete_failed", failed.label, "the failure is grouped by its cause")
            assertEquals("conflict", failed.error.message, "the failure is the write's own failure")
            assertTrue(reminderRepo.reminders.value.isEmpty(), "the cleanup went through before the write that failed")
            assertTrue(taskRepo.exists(TaskId("t1")), "the tasks stay: the reminders are gone, the tasks are not")
        }

    /**
     * A cleanup that failed keeps every task of the batch: the write is not attempted
     * at all, not even for the tasks whose reminders were cleaned.
     */
    @Test
    fun `a failed cleanup does not write any task of the batch`() =
        runTest {
            taskRepo.seed(task("t1"), task("t2"))
            reminderRepo.seed(reminder("r1", "t1"), reminder("r2", "t2"))
            reminderRepo.deleteByTaskOverride = Result.failure(IllegalStateException("disk full"))
            val written = mutableListOf<TaskId>()
            taskRepo.onSoftDelete { written += it }
            val deletion = AgendaTaskDeletion(deps())

            val outcome = deletion.bulkDelete(listOf(TaskId("t1"), TaskId("t2")))

            val failed = assertIs<AgendaDeleteOutcome.Failed>(outcome, "the delete failed: $outcome")
            assertEquals("agenda.reminder_cleanup_failed", failed.label, "the failure is grouped by its cause")
            assertTrue(written.isEmpty(), "no task row is written when the cleanup failed: $written")
            assertTrue(taskRepo.exists(TaskId("t1")), "the first task survives")
            assertTrue(taskRepo.exists(TaskId("t2")), "the second task survives")
        }

    /**
     * A cancellation is not a failed delete: it propagates.
     *
     * The caller is gone, so there is nobody to tell that the delete failed — and a
     * cancellation that was turned into an ordinary failure would be reported to the
     * user as if the delete had been tried and refused.
     */
    @Test
    fun `a cancellation propagates instead of becoming a failed delete`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            // The cancellation arrives in the row-delete/transaction phase, before the
            // commit: the transaction rolls back, the task write never runs, and the
            // post-commit alarm cancellation is not reached.
            reminderRepo.deleteByTaskOverride =
                Result.failure(CancellationException("the caller is gone"))
            val deletion = AgendaTaskDeletion(deps())

            assertFailsWith<CancellationException> {
                deletion.delete(TaskId("t1"))
            }

            assertTrue(taskRepo.exists(TaskId("t1")), "the task is untouched")
        }

    /**
     * An alarm that could not be confirmed stopped is not a reason to keep the rows:
     * the rows go, so an alarm that fires afterwards finds nothing to deliver.
     */
    @Test
    fun `an unconfirmed cancellation still removes the rows and the task`() =
        runTest {
            taskRepo.seed(task("t1"))
            reminderRepo.seed(reminder("r1", "t1"))
            val deletion =
                AgendaTaskDeletion(
                    deps(
                        scheduler =
                            object : ReminderScheduler {
                                override val isSupported: Boolean = true

                                override suspend fun schedule(reminder: Reminder) = Unit

                                override suspend fun cancel(
                                    id: ReminderId,
                                    userId: UserId,
                                ): ReminderCancelOutcome = ReminderCancelOutcome.Unconfirmed("no answer")

                                override suspend fun cancelByTask(
                                    taskId: TaskId,
                                    userId: UserId,
                                ): ReminderCancelOutcome = ReminderCancelOutcome.Unconfirmed("no answer")
                            },
                    ),
                )

            val outcome = deletion.delete(TaskId("t1"))

            assertIs<AgendaDeleteOutcome.Deleted>(outcome, "an unconfirmed alarm does not block the delete: $outcome")
            assertTrue(reminderRepo.reminders.value.isEmpty(), "the rows go with the task")
        }

    /**
     * A reminder store that pauses the cleanup right after the rows are gone.
     *
     * That is the gap the invariant is about: the reminders of a task that is on its
     * way out are already gone, and the task row is not written yet. A reminder created
     * in that gap would outlive the task.
     */
    private class PausingReminderRepository : FakeReminderRepository() {
        val rowsDeleted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun deleteByTask(taskId: TaskId): Result<Unit> {
            val result = super.deleteByTask(taskId)
            rowsDeleted.complete(Unit)
            release.await()
            return result
        }
    }

    private fun recordingScheduler(sink: MutableList<ReminderId>) =
        object : ReminderScheduler {
            override val isSupported: Boolean = true

            override suspend fun schedule(reminder: Reminder) = Unit

            override suspend fun cancel(
                id: ReminderId,
                userId: UserId,
            ): ReminderCancelOutcome {
                sink += id
                return ReminderCancelOutcome.Cancelled
            }

            override suspend fun cancelByTask(
                taskId: TaskId,
                userId: UserId,
            ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled
        }
}
