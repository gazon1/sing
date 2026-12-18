package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotifier
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The catch-up arms the moment the row names **now**, not the snapshot it enumerated.
 *
 * ## The defect this pins
 *
 * The boot catch-up enumerates the future reminders and arms each of them. The
 * enumeration is a snapshot, and between the snapshot and the arm the user can re-time
 * the reminder - that is the whole point of the reminder being editable. The re-time
 * happens under the reminder coordinator: it cancels the old alarm, arms the new one
 * and writes the new moment into the row.
 *
 * An arm that happens outside that coordinator does not know about the re-time. It arms
 * the moment the snapshot named, over the alarm the re-time armed, and the row says
 * something else:
 *
 * ```
 * row:      18:00 -> 19:00   (the user's re-time, under the coordinator)
 * alarm:    19:00 -> 18:00   (the catch-up, from the snapshot it read earlier)
 * ```
 *
 * The two halves now disagree, and the disagreement is silent: at 18:00 the delivery
 * sees that the alarm names a moment the row does not and refuses to show anything
 * (that is the guard against a stale delivery doing its job), and at 19:00 there is no
 * alarm left to fire. **The reminder is never delivered**, and both halves of the
 * contract - the row and the alarm - look fine on their own.
 *
 * ## Why the fix is a critical section and not a re-read
 *
 * Re-reading the row right before the arm closes the window only by luck: the re-time
 * could land between the re-read and the arm. What closes it is the coordinator - the
 * re-time and the arm are two changes to the same reminder, so they are serialized, and
 * the arm reads the row inside the same critical section in which it arms. One of the
 * two happens entirely first, and the second one sees the first one's result.
 *
 * The test makes that ordering deterministic without a single delay: the repository
 * hands the catch-up its snapshot and the user re-times the reminder *before* the
 * catch-up acts on it.
 */
@Tag("fast")
class AlarmHandlerCatchUpCoordinationTest {
    /** The one owner of reminder changes; the catch-up and the re-time share it. */
    private val coordinator = ReminderMutationCoordinator()

    private val clock = FakeClock()
    private val notifier = FakeNotifier()

    /** A scheduler that remembers every alarm it was asked to arm, and the moment it named. */
    private class RecordingScheduler : ReminderScheduler {
        val armed = mutableListOf<Reminder>()

        override val isSupported: Boolean = true

        override suspend fun schedule(reminder: Reminder) {
            armed += reminder
        }

        override suspend fun cancel(
            id: ReminderId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled

        override suspend fun cancelByTask(
            taskId: TaskId,
            userId: UserId,
        ): ReminderCancelOutcome = ReminderCancelOutcome.Cancelled
    }

    /**
     * A repository that hands out its enumeration and lets the world move on before the
     * caller acts on it.
     *
     * The snapshot is taken first and the re-time happens afterwards, so the caller
     * receives exactly the stale view a real enumeration can produce.
     */
    private class SnapshotThenMoveRepository(
        private val delegate: ReminderRepository,
        private val afterSnapshot: suspend () -> Unit,
    ) : ReminderRepository by delegate {
        override fun observeAllProfiles(): Flow<List<Reminder>> =
            flow {
                val snapshot = delegate.observeAllProfiles().first()
                afterSnapshot()
                emit(snapshot)
            }
    }

    private fun handler(
        reminderRepo: ReminderRepository,
        scheduler: ReminderScheduler,
    ) = AlarmHandler(
        reminderRepo = reminderRepo,
        reminderScheduler = scheduler,
        delivery = ReminderDelivery(reminderRepo, FakeTaskRepository(), notifier, coordinator),
        notifier = notifier,
        clock = clock,
        reminderMutationCoordinator = coordinator,
    )

    private fun reminder(fireAt: Long) =
        Reminder(
            id = ReminderId("r1"),
            taskId = TaskId("t1"),
            userId = TestUsers.DEFAULT,
            type = ReminderType.Gentle,
            offsetMinutes = 15,
            fireAt = fireAt,
            recurringPattern = null,
        )

    @Test
    fun `the catch-up arms the moment the row names now, not the snapshot it enumerated`() =
        runTest {
            val now = clock.now().toEpochMilliseconds()
            val repo = FakeReminderRepository()
            val original = reminder(fireAt = now + 60_000)
            repo.seed(original)
            val scheduler = RecordingScheduler()

            // The user re-times the reminder after the catch-up has enumerated it and
            // before it arms it: the row is written and the new alarm is armed, both
            // under the coordinator, exactly as the task detail slot does it.
            val reTimed = original.copy(fireAt = now + 120_000)
            val repository =
                SnapshotThenMoveRepository(repo) {
                    coordinator.mutate {
                        repo.upsert(reTimed)
                        scheduler.schedule(reTimed)
                    }
                }

            handler(repository, scheduler).catchUp()

            assertEquals(
                setOf(reTimed.fireAt),
                scheduler.armed.map { it.fireAt }.toSet(),
                "The catch-up armed a moment the row no longer names. The row and the alarm now " +
                    "disagree, the delivery refuses the stale alarm, and the reminder the user " +
                    "set is never delivered.",
            )
            assertEquals(
                reTimed,
                repo.reminders.value[reTimed.id.value],
                "the row itself must still name the moment the user set",
            )
        }
}
