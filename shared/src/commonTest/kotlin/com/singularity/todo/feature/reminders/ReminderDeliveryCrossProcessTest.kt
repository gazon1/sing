package com.singularity.todo.feature.reminders

import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.concurrent.Volatile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The delivery, and the reminder it is about to show, in two processes.
 *
 * ## The race this covers
 *
 * The Desktop delivers a one-shot reminder in the `fire-reminder` process that systemd runs — a
 * second JVM with its own mutex, its own Koin graph, and no way to see the app's mutex.
 * Two mutexes do not serialize anything, so the delivery could read the row, let the app
 * move the reminder, and then show the notification for the moment the reminder no longer
 * names. The re-read before the retirement does not help: by then the notification is on
 * the user's screen.
 *
 * So the delivery's check and its show have to be one critical section that the other
 * process also takes — see [CrossProcessReminderLock].
 *
 * ## How the race is reproduced
 *
 * The pause point is the title read: the delivery reads the row, compares the fire
 * moment, and only then reads the task title — a suspending call, and therefore a place
 * where the delivery can be stopped between the check and the show. The other owner
 * changes the row while the delivery is stopped there.
 *
 * With the cross-process lock, the other owner cannot get in: the row is still the one the
 * delivery checked, and the notification it shows is the one the row names. Without it,
 * the other owner gets in, the row changes under the delivery, and the notification is
 * for a moment the row no longer names — which is the defect, reproduced.
 *
 * Everything here runs on the test scheduler: the lock is a coroutine mutex, so the
 * blocked owner suspends instead of parking a thread, and the interleaving is exact
 * rather than a race between real threads.
 */
@Tag("fast")
class ReminderDeliveryCrossProcessTest {
    private companion object {
        const val FIRE_AT = 1_800_000_000_000L
    }

    /**
     * The lock the two "processes" share.
     *
     * A stand-in for the Desktop lock file: one lock, two owners, and a flag that says
     * whether it is held — which is what lets a test ask whether the notification was
     * shown inside the critical section.
     */
    private class SharedLock : CrossProcessReminderLock {
        private val mutex = Mutex()

        @Volatile
        var held: Boolean = false
            private set

        override suspend fun <T> withLock(block: suspend () -> T): T =
            mutex.withLock {
                held = true
                try {
                    block()
                } finally {
                    held = false
                }
            }
    }

    /**
     * A task repository that stops the delivery between the check and the show.
     *
     * The title read is the suspending call that happens in between, so this is where the
     * delivery waits — and where the other process tries to change the row.
     */
    private class PausingTaskRepository(
        private val entered: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : FakeTaskRepository() {
        override suspend fun get(id: TaskId): Task? {
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            return super.get(id)
        }
    }

    /** A notifier that records what it was told, and when the lock was held. */
    private class RecordingNotifier(private val onPost: () -> Unit = {}) : Notifier {
        override val isSupported: Boolean = true
        val posts = mutableListOf<String>()

        override fun post(
            tag: String,
            title: String,
            body: String,
            viewId: String?,
        ) {
            onPost()
            posts += title
        }
    }

    private fun reminder() =
        Reminder(
            id = ReminderId("r1"),
            taskId = TaskId("t1"),
            userId = TestUsers.DEFAULT,
            type = ReminderType.Gentle,
            offsetMinutes = 15,
            fireAt = FIRE_AT,
            recurringPattern = null,
        )

    /**
     * The guarantee: while the delivery holds the lock, the row cannot change.
     *
     * The other owner is a second coordinator with its own mutex — the app's mutex and
     * the delivery's mutex do not overlap, which is the whole point — and the shared lock
     * is what stops the two of them from interleaving.
     */
    @Test
    fun `a change by another owner cannot land between the check and the show`() =
        runTest {
            val lock = SharedLock()
            val reminderRepo = FakeReminderRepository()
            val row = reminder()
            reminderRepo.seed(row)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val taskRepo = PausingTaskRepository(entered, release)
            taskRepo.seed(testTask(id = row.taskId, title = "A task"))
            var lockHeldAtPost = false
            val notifier = RecordingNotifier { lockHeldAtPost = lock.held }
            val delivery =
                ReminderDelivery(reminderRepo, taskRepo, notifier, ReminderMutationCoordinator(lock))
            val otherOwner = ReminderMutationCoordinator(lock)

            val fire = async { delivery.fire(row.id, row.userId, row.fireAt) }
            runCurrent()
            // The delivery has read the row, compared the fire moment, and is now inside
            // the critical section, waiting for the title.
            assertTrue(entered.isCompleted, "the delivery must be inside the critical section")

            val moved =
                async {
                    otherOwner.mutate {
                        reminderRepo.upsert(row.copy(fireAt = row.fireAt + 60_000))
                    }
                }
            runCurrent()

            assertFalse(moved.isCompleted, "the other owner waits for the critical section")
            assertEquals(
                row.fireAt,
                reminderRepo.reminders.value[row.id.value]?.fireAt,
                "the row cannot change while the delivery holds the lock",
            )

            release.complete(Unit)
            runCurrent()

            assertEquals(ReminderDelivery.Outcome.Posted, fire.await())
            assertEquals(1, notifier.posts.size, "the notification is shown")
            assertTrue(
                lockHeldAtPost,
                "the notification is shown inside the critical section, not after it",
            )

            moved.await()
            assertEquals(
                row.fireAt + 60_000,
                reminderRepo.reminders.value[row.id.value]?.fireAt,
                "the change lands once the delivery is done",
            )
        }

    /**
     * The race, reproduced: without the cross-process lock the row changes under the
     * delivery, and the notification is for a moment the row no longer names.
     *
     * This test is the defect's shape, not a behaviour to keep: it says what happens when
     * the delivery and the other owner do not share a lock. The test above is the same
     * race with the lock in place, and it shows the change cannot land.
     */
    @Test
    fun `without a cross-process lock the row changes between the check and the show`() =
        runTest {
            val reminderRepo = FakeReminderRepository()
            val row = reminder()
            reminderRepo.seed(row)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val taskRepo = PausingTaskRepository(entered, release)
            taskRepo.seed(testTask(id = row.taskId, title = "A task"))
            val notifier = RecordingNotifier()
            // The default coordinator: an in-process mutex, which the other owner does
            // not share, because it is another process.
            val delivery =
                ReminderDelivery(reminderRepo, taskRepo, notifier, ReminderMutationCoordinator())
            val otherOwner = ReminderMutationCoordinator()

            val fire = async { delivery.fire(row.id, row.userId, row.fireAt) }
            runCurrent()
            assertTrue(entered.isCompleted)

            val moved =
                async {
                    otherOwner.mutate {
                        reminderRepo.upsert(row.copy(fireAt = row.fireAt + 60_000))
                    }
                }
            moved.await()
            assertEquals(
                row.fireAt + 60_000,
                reminderRepo.reminders.value[row.id.value]?.fireAt,
                "the row changed while the delivery was between the check and the show",
            )

            release.complete(Unit)
            runCurrent()

            assertEquals(ReminderDelivery.Outcome.Posted, fire.await())
            assertEquals(1, notifier.posts.size, "and the stale notification is shown")
        }

    /**
     * A reminder that was moved before the delivery started is not shown at the old
     * moment: the fire belongs to an alarm the row no longer has.
     */
    @Test
    fun `a reminder moved before the fire is not shown at the old moment`() =
        runTest {
            val lock = SharedLock()
            val reminderRepo = FakeReminderRepository()
            val row = reminder()
            reminderRepo.seed(row)
            val taskRepo = FakeTaskRepository()
            taskRepo.seed(testTask(id = row.taskId, title = "A task"))
            val notifier = RecordingNotifier()
            val delivery =
                ReminderDelivery(reminderRepo, taskRepo, notifier, ReminderMutationCoordinator(lock))

            val moved =
                ReminderMutationCoordinator(lock).mutate {
                    reminderRepo.upsert(row.copy(fireAt = row.fireAt + 60_000))
                }
            assertTrue(moved.isSuccess)

            val outcome = delivery.fire(row.id, row.userId, row.fireAt)

            assertEquals(ReminderDelivery.Outcome.Superseded, outcome)
            assertTrue(notifier.posts.isEmpty(), "the notification for the old moment is not shown")
            assertNotNull(
                reminderRepo.reminders.value[row.id.value],
                "the row that is stored now belongs to whoever changed it",
            )
        }
}
