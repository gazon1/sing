package com.singularity.todo.feature.reminders

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.database.textIndex
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.sync.FakeSyncRepository
import com.singularity.todo.feature.reminders.data.ReminderRepositoryImpl
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeReminderScheduler
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [TaskReminderCleanup] against a real Room database, a real [RoomUnitOfWork], a real
 * [ReminderRepositoryImpl] and a real [TaskRepositoryImpl].
 *
 * The common-test fakes carry the policy and the ordering, but an in-memory fake has no
 * transaction to roll back: a delete that "failed" in the fake either did not mutate or mutated
 * a map that nothing restores. The one claim issue #3873 rests on — that the reminder-row delete
 * and the task write commit together or not at all — can only be observed against SQLite, so it
 * lives here, next to `UnitOfWorkIsAtomicTest`.
 *
 * The task write under test is the production `TaskRepositoryImpl.softDelete`, which updates the
 * task row and enqueues its sync patch through the same [UnitOfWork]; the only injected failure is
 * an exception after that real write but before the outer transaction commits, which is the
 * deterministic way to observe a rollback of real writes.
 *
 * `slow` / `slow:data` means the class opens a real database file/driver, per the tag strategy;
 * it is not about wall-clock time.
 */
@Tag("slow")
@Tag("slow:data")
class TaskReminderCleanupAtomicityTest {
    @field:AutoClose
    val fixture = DatabaseTestFixture.inMemory()

    private val userId = UserId("user-1")
    private val taskId = TaskId("task-1")
    private val now = 1_700_000_000_000L

    private data class Wired(
        val db: AppDatabase,
        val repo: ReminderRepositoryImpl,
        val taskRepo: TaskRepositoryImpl,
        val unitOfWork: UnitOfWork,
        val cleanup: TaskReminderCleanup,
        val scheduler: FakeReminderScheduler,
    )

    private fun wired(
        database: AppDatabase = fixture.database(),
        scheduler: FakeReminderScheduler = FakeReminderScheduler(),
    ): Wired {
        val unitOfWork = RoomUnitOfWork(database)
        val currentUser = FakeProfileAwareCurrentUser(userId)
        val repo =
            ReminderRepositoryImpl(
                dao = database.reminderDao(),
                clock = FakeClock(),
                currentUser = currentUser,
                unitOfWork = unitOfWork,
            )
        val taskRepo =
            TaskRepositoryImpl(
                taskDao = database.taskDao(),
                textIndex = database.textIndex(currentUser),
                clock = FakeClock(),
                currentUser = currentUser,
                syncRepository = FakeSyncRepository(),
                unitOfWork = unitOfWork,
                dependencyValidator = DependencyValidatorImpl(database.taskDao(), currentUser),
            )
        val cleanup = TaskReminderCleanup(scheduler, repo, unitOfWork, ReminderMutationCoordinator())
        return Wired(database, repo, taskRepo, unitOfWork, cleanup, scheduler)
    }

    private fun reminder(
        id: String = "r1",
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

    private fun task(id: String = taskId.value) =
        Task(
            id = TaskId(id),
            title = "task $id",
            userId = userId,
            createdAt =
                kotlin.time.Clock.System
                    .now(),
            updatedAt =
                kotlin.time.Clock.System
                    .now(),
        )

    private suspend fun seedTask(
        w: Wired,
        id: String = taskId.value,
    ) {
        w.taskRepo.create(task(id)).getOrThrow()
    }

    private suspend fun seed(
        db: AppDatabase,
        vararg reminders: Reminder,
    ) {
        reminders.forEach { db.reminderDao().upsert(it.toEntity(now)) }
    }

    @Test
    fun `a real task write failure rolls back the reminder deletion and the task update`() =
        runTest {
            val w = wired()
            seedTask(w)
            seed(w.db, reminder())
            w.scheduler.schedule(reminder())
            var realWriteRan = false

            val result =
                w.cleanup.withRemindersRemoved(taskId, userId) {
                    // The production task write joins this transaction: UPDATE tasks + sync outbox.
                    w.taskRepo.softDelete(taskId).getOrThrow()
                    realWriteRan = true
                    // A failure after the write but before commit aborts the whole transaction.
                    throw IllegalStateException("injected failure before commit")
                }

            assertTrue(result.isFailure, "the write failed: $result")
            assertTrue(realWriteRan, "the real softDelete ran inside the transaction")
            assertNotNull(
                w.db.reminderDao().getById("r1", userId.value),
                "the reminder row survived the rolled-back task write",
            )
            val taskRow = w.db.taskDao().getByIdForUser(taskId.value, userId.value)
            assertNotNull(taskRow, "the task still exists")
            assertNull(
                taskRow.archivedAt,
                "the task softDelete rolled back together with the reminder delete",
            )
            assertEquals(
                emptyList<ReminderId>(),
                w.scheduler.cancelled,
                "no alarm is cancelled before the transaction commits",
            )
        }

    @Test
    fun `a committed real task write and reminder delete commit together and cancel after commit`() =
        runTest {
            val w =
                wired(
                    scheduler =
                        FakeReminderScheduler(
                            cancelOutcome = ReminderCancelOutcome.Unconfirmed("manager gone"),
                        ),
                )
            seedTask(w)
            seed(w.db, reminder())
            w.scheduler.schedule(reminder())
            var writeRan = false

            val result =
                w.cleanup.withRemindersRemoved(taskId, userId) {
                    writeRan = true
                    w.taskRepo.softDelete(taskId).getOrThrow()
                }

            assertTrue(result.isSuccess, "the cleanup committed: $result")
            assertTrue(writeRan, "the task write ran")
            assertNull(
                w.db.reminderDao().getById("r1", userId.value),
                "the reminder row is deleted and the delete committed",
            )
            val taskRow = w.db.taskDao().getByIdForUser(taskId.value, userId.value)
            assertNotNull(taskRow, "the task exists")
            assertNotNull(
                taskRow.archivedAt,
                "the task softDelete committed together with the reminder delete",
            )
            assertEquals(
                listOf(ReminderId("r1")),
                w.scheduler.cancelled,
                "the alarm is cancelled only after the commit",
            )

            // The cancellation was Unconfirmed, so the fake kept the alarm armed — but the row
            // is gone, so a later fire finds nothing to deliver.
            val notifier = FakeNotifier(supported = true)
            val outcome =
                ReminderDelivery(
                    w.repo,
                    FakeTaskRepository(),
                    notifier,
                    ReminderMutationCoordinator(),
                ).fire(ReminderId("r1"), userId, 1_000L)

            assertEquals(ReminderDelivery.Outcome.NotFound, outcome, "the leftover alarm has no row")
            assertTrue(notifier.posts.isEmpty(), "nothing is shown for a deleted reminder")
        }

    @Test
    fun `a batch rolls back every reminder delete when the task write fails`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val w = wired()
            seed(w.db, reminder("r1", first), reminder("r2", second))

            val result =
                w.cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    throw IllegalStateException("the series archive could not be written")
                }

            assertTrue(result.isFailure, "the batch write failed: $result")
            assertNotNull(w.db.reminderDao().getById("r1", userId.value), "r1 delete rolled back")
            assertNotNull(w.db.reminderDao().getById("r2", userId.value), "r2 delete rolled back")
            assertEquals(
                emptyList<ReminderId>(),
                w.scheduler.cancelled,
                "no alarm is cancelled when the batch transaction rolls back",
            )
        }

    /**
     * The first member's reminder delete really executes against SQLite; the second delete is
     * refused by a narrow decorator over the real repository. The failure happens halfway through
     * the row-deletion loop, before the task write, so the transaction must roll back the first
     * delete and no task may be archived and no alarm cancelled.
     */
    @Test
    fun `a failure halfway through the batch rolls back the first delete and writes no task`() =
        runTest {
            val first = TaskId("task-1")
            val second = TaskId("task-2")
            val w = wired()
            seedTask(w, first.value)
            seedTask(w, second.value)
            seed(w.db, reminder("r1", first), reminder("r2", second))

            val delegate: ReminderRepository = w.repo
            val failSecondDelete =
                object : ReminderRepository by delegate {
                    override suspend fun deleteByTask(taskId: TaskId): Result<Unit> =
                        if (taskId == second) {
                            Result.failure(IllegalStateException("the second delete is refused"))
                        } else {
                            delegate.deleteByTask(taskId)
                        }
                }
            val cleanup =
                TaskReminderCleanup(w.scheduler, failSecondDelete, w.unitOfWork, ReminderMutationCoordinator())
            var writeRan = false

            val result =
                cleanup.withRemindersRemoved(listOf(first, second), userId) {
                    writeRan = true
                }

            assertTrue(result.isFailure, "the mid-batch failure is reported: $result")
            assertFalse(writeRan, "the task write does not run after row deletion fails")
            assertNotNull(
                w.db.reminderDao().getById("r1", userId.value),
                "the first member's delete rolled back",
            )
            assertNotNull(
                w.db.reminderDao().getById("r2", userId.value),
                "the second member's row was never deleted",
            )
            listOf(first, second).forEach { id ->
                assertNull(
                    w.db
                        .taskDao()
                        .getByIdForUser(id.value, userId.value)
                        ?.archivedAt,
                    "no member is archived when the batch rolls back: ${id.value}",
                )
            }
            assertEquals(
                emptyList<ReminderId>(),
                w.scheduler.cancelled,
                "no alarm is cancelled when row deletion fails before commit",
            )
        }

    /**
     * Commit/rollback durability across a graceful close + reopen: after an orderly `db.close()`
     * and a new connection to the same file, a rolled-back cleanup still has task + reminder rows
     * together, and a committed cleanup has both removed.
     *
     * This is NOT a process-crash test. `close()` is an orderly shutdown, not a SIGKILL of the JVM
     * in the middle of a transaction, so it does not prove recovery from an abrupt process death
     * and it does not close #3869. The unproven #3873 criterion is the kill-before-commit /
     * kill-after-commit boundary reopened by a brand-new process; that subprocess crash harness is
     * deferred to #3869.
     */
    @Test
    fun `the rollback and commit outcomes are durable across a database reopen`() =
        runTest {
            // Outcome 1: the write failed, the transaction rolled back; after reopen the row is
            // still there with its task.
            val rolledBack = DatabaseTestFixture.onDisk()
            try {
                val db1 = rolledBack.database()
                val w1 = wired(db1)
                seedTask(w1)
                seed(db1, reminder())
                w1.cleanup.withRemindersRemoved(taskId, userId) {
                    w1.taskRepo.softDelete(taskId).getOrThrow()
                    throw IllegalStateException("write failed before commit")
                }
                db1.close()

                val reopened1 = rolledBack.reopen()
                assertNotNull(
                    reopened1.reminderDao().getById("r1", userId.value),
                    "the rolled-back outcome survives reopen: the reminder row remains",
                )
                assertNotNull(
                    reopened1.taskDao().getByIdForUser(taskId.value, userId.value),
                    "the rolled-back task survives reopen",
                )
            } finally {
                rolledBack.close()
            }

            // Outcome 2: the cleanup committed (real task softDelete); after reopen both are gone.
            val committed = DatabaseTestFixture.onDisk()
            try {
                val db2 = committed.database()
                val w2 = wired(db2)
                seedTask(w2)
                seed(db2, reminder())
                w2.cleanup.withRemindersRemoved(taskId, userId) {
                    w2.taskRepo.softDelete(taskId).getOrThrow()
                }
                db2.close()

                val reopened2 = committed.reopen()
                assertNull(
                    reopened2.reminderDao().getById("r1", userId.value),
                    "the committed outcome survives reopen: the reminder row is gone",
                )
                assertNotNull(
                    reopened2.taskDao().getByIdForUser(taskId.value, userId.value)?.archivedAt,
                    "the committed task softDelete survives reopen",
                )
            } finally {
                committed.close()
            }
        }
}
