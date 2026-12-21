package com.singularity.todo.feature.reminders

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.data.ReminderRepositoryImpl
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [TaskReminderCleanup] against a real Room database and a real [RoomUnitOfWork].
 *
 * The common-test fakes carry the policy and the ordering, but an in-memory fake has no
 * transaction to roll back: a delete that "failed" in the fake either did not mutate or mutated
 * a map that nothing restores. The one claim issue #3873 rests on — that the reminder-row delete
 * and the task write commit together or not at all — can only be observed against SQLite, so it
 * lives here, next to `UnitOfWorkIsAtomicTest`.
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
        val unitOfWork: UnitOfWork,
        val cleanup: TaskReminderCleanup,
        val scheduler: FakeReminderScheduler,
    )

    private fun wired(
        database: AppDatabase = fixture.database(),
        scheduler: FakeReminderScheduler = FakeReminderScheduler(),
    ): Wired {
        val unitOfWork = RoomUnitOfWork(database)
        val repo =
            ReminderRepositoryImpl(
                dao = database.reminderDao(),
                clock = FakeClock(),
                currentUser = FakeProfileAwareCurrentUser(userId),
                unitOfWork = unitOfWork,
            )
        val cleanup = TaskReminderCleanup(scheduler, repo, unitOfWork, ReminderMutationCoordinator())
        return Wired(database, repo, unitOfWork, cleanup, scheduler)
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

    private suspend fun seed(
        db: AppDatabase,
        vararg reminders: Reminder,
    ) {
        reminders.forEach { db.reminderDao().upsert(it.toEntity(now)) }
    }

    @Test
    fun `a task write failure rolls back the reminder deletion and cancels no alarm`() =
        runTest {
            val w = wired()
            seed(w.db, reminder())
            w.scheduler.schedule(reminder())
            var writeRan = false

            val result =
                w.cleanup.withRemindersRemoved(taskId, userId) {
                    writeRan = true
                    throw IllegalStateException("the task row could not be written")
                }

            assertTrue(result.isFailure, "the write failed: $result")
            assertTrue(writeRan, "the write lambda was attempted and threw")
            assertNotNull(
                w.db.reminderDao().getById("r1", userId.value),
                "the reminder row survived the rolled-back task write",
            )
            assertEquals(
                emptyList<ReminderId>(),
                w.scheduler.cancelled,
                "no alarm is cancelled before the transaction commits",
            )
        }

    @Test
    fun `a committed cleanup deletes the rows and cancels the alarms after commit`() =
        runTest {
            val w =
                wired(
                    scheduler =
                        FakeReminderScheduler(
                            cancelOutcome = ReminderCancelOutcome.Unconfirmed("manager gone"),
                        ),
                )
            seed(w.db, reminder())
            w.scheduler.schedule(reminder())
            var writeRan = false

            val result =
                w.cleanup.withRemindersRemoved(taskId, userId) {
                    writeRan = true
                }

            assertTrue(result.isSuccess, "the cleanup committed: $result")
            assertTrue(writeRan, "the task write ran")
            assertNull(
                w.db.reminderDao().getById("r1", userId.value),
                "the reminder row is deleted and the delete committed",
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
     * The two outcomes a crash can leave behind are both durable across a reopen: the
     * rolled-back state (task + rows together) and the committed state (both removed).
     *
     * This is the database-level restart boundary; killing the JVM process itself is #3869.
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
                seed(db1, reminder())
                w1.cleanup.withRemindersRemoved(taskId, userId) {
                    throw IllegalStateException("write failed before commit")
                }
                db1.close()

                val reopened1 = rolledBack.reopen()
                assertNotNull(
                    reopened1.reminderDao().getById("r1", userId.value),
                    "the rolled-back outcome survives restart: the row remains",
                )
            } finally {
                rolledBack.close()
            }

            // Outcome 2: the cleanup committed; after reopen the row is gone.
            val committed = DatabaseTestFixture.onDisk()
            try {
                val db2 = committed.database()
                val w2 = wired(db2)
                seed(db2, reminder())
                w2.cleanup.withRemindersRemoved(taskId, userId) { }
                db2.close()

                val reopened2 = committed.reopen()
                assertNull(
                    reopened2.reminderDao().getById("r1", userId.value),
                    "the committed outcome survives restart: the row is gone",
                )
            } finally {
                committed.close()
            }
        }
}
