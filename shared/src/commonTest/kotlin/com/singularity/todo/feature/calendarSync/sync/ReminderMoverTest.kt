package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a move of a reminder leaves behind when one of its three acts fails.
 *
 * A move is three acts on two halves of one reminder: cancel the old alarm, arm the
 * replacement, write the row. The row and the alarm have to agree — a row that names a
 * moment no alarm will fire is a reminder that never arrives, and a live alarm over a row
 * that says something else delivers the reminder at the wrong moment.
 *
 * These tests are about the failure branches: what the move does when the cancellation
 * fails, when the arming is refused, and when the write fails. The cancellation branches
 * are covered in [GoogleTaskApplierReminderMoveTest], where the move is driven through the
 * calendar sync.
 */
@Tag("fast")
class ReminderMoverTest {
    private val utc = TimeZone.UTC
    private val userId = TestUsers.DEFAULT
    private val noon = LocalDateTime(2026, 3, 4, 12, 0).toInstant(utc)
    private val twoDaysLater = LocalDateTime(2026, 3, 6, 12, 0).toInstant(utc)

    private val repository = FakeReminderRepository()

    private fun task(dueDate: LocalDate) =
        testTask(
            id = TaskId("task-1"),
            title = "Dentist",
            dueDate = dueDate,
            dueTime = LocalTime(12, 0),
            userId = userId,
        )

    private fun reminder(fireAt: Long) =
        Reminder(
            id = ReminderId("rem-1"),
            taskId = TaskId("task-1"),
            userId = userId,
            type = ReminderType.Gentle,
            offsetMinutes = -10,
            fireAt = fireAt,
            recurringPattern = null,
        )

    private fun mover(
        scheduler: ReminderScheduler,
        repository: ReminderRepository = this.repository,
    ) = ReminderMover(
        reminderRepository = repository,
        reminderScheduler = scheduler,
        userId = userId,
        timeZone = { utc },
    )

    /** The row as the user left it: ten minutes before noon on the 4th. */
    private val originalFireAt = noon.toEpochMilliseconds() - 600_000

    /** The moment the row would have if the move succeeded. */
    private val shiftedFireAt = twoDaysLater.toEpochMilliseconds() - 600_000

    /**
     * A cancellation that failed leaves the old alarm alone.
     *
     * The old alarm may still be live, and a replacement armed over it would leave two
     * alarms for one reminder — and the old one would deliver the reminder at the moment
     * the user has moved away from. So nothing is armed, and the row keeps its time.
     */
    @Test
    fun `a failed cancellation arms nothing`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val scheduler = ScriptedScheduler(cancelFailure = IllegalStateException("the manager did not answer"))
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move that did not happen moves nothing")
            assertEquals(emptyList(), scheduler.arms, "no replacement is armed over a live alarm")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
        }

    /**
     * A cancellation the platform could not confirm is the same case: the old alarm may
     * still be live, so nothing is armed over it.
     */
    @Test
    fun `an unconfirmed cancellation arms nothing`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val scheduler =
                ScriptedScheduler(cancelOutcome = ReminderCancelOutcome.Unconfirmed("the manager did not answer"))
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move that did not happen moves nothing")
            assertEquals(emptyList(), scheduler.arms, "no replacement is armed over an alarm that may still exist")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertEquals(
                originalFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the alarm that may still be live still fires at the moment the row names",
            )
        }

    /**
     * A refused arming leaves the reminder as the user left it.
     *
     * The row still says the old time, so the old alarm is the one that belongs to it:
     * it is put back, and the row is not written.
     */
    @Test
    fun `a refused arming keeps the row and restores the previous alarm`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val scheduler = ScriptedScheduler(refusedArmings = 1)
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move that did not happen moves nothing")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row is not rewritten when the replacement was refused",
            )
            assertEquals(
                originalFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the alarm that belongs to the row is armed again",
            )
        }

    /**
     * A failed write drops the replacement and restores the previous alarm.
     *
     * The alarm is armed but the row was not written: the row never held the new time,
     * so the previous alarm is the one that belongs to it. The replacement is stopped
     * first — a live alarm over a row that says something else delivers the reminder at
     * the wrong moment.
     */
    @Test
    fun `a failed write drops the replacement and restores the previous alarm`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            repository.upsertOverride = Result.failure(IllegalStateException("the store is down"))
            val scheduler = ScriptedScheduler()
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move whose row was not written is not a move")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertEquals(
                originalFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the replacement is gone and the previous alarm is armed again",
            )
            assertTrue(
                scheduler.arms.any { it.fireAt == shiftedFireAt },
                "the replacement was armed before the write was attempted",
            )
        }

    /**
     * A repository that throws while the row is written is the same failure as a write
     * that reports itself as failed.
     *
     * The exception is not a `Result`, so a caller that only inspected the result would
     * read the write as a success. The row was not written either way, so the alarm that
     * belongs to it is the previous one, and the previous one is armed again.
     */
    @Test
    fun `a repository that throws during the write drops the replacement and restores the previous alarm`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            repository.upsertException = IllegalStateException("the store is down")
            val scheduler = ScriptedScheduler()
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move whose row was not written is not a move")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertEquals(
                originalFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the replacement is gone and the previous alarm is armed again",
            )
            assertTrue(
                scheduler.arms.any { it.fireAt == shiftedFireAt },
                "the replacement was armed before the write was attempted",
            )
        }

    /**
     * A compensation that cannot stop the replacement arms nothing over the row.
     *
     * The previous alarm cannot be put back while the replacement may still be armed:
     * two alarms for one reminder would deliver it at a moment the row does not name. So
     * the repair gives up and says so — the row keeps its time, and no alarm is armed.
     */
    @Test
    fun `a compensation that cannot stop the replacement arms nothing`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val scheduler = ScriptedScheduler(refusedArmings = 1, cancelFailureFromCall = 2)
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move that did not happen moves nothing")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertNull(
                scheduler.armedFor(ReminderId("rem-1"), userId),
                "no alarm is armed when the previous one cannot be put back safely",
            )
        }

    /**
     * A previous alarm that cannot be restored leaves the reminder without an alarm.
     *
     * The row keeps its time and no alarm is armed: the row and the alarm do not say
     * different things, and the next re-arm can put the alarm back. The move is not
     * reported as a move.
     */
    @Test
    fun `a previous alarm that cannot be restored leaves the reminder without an alarm`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val scheduler = ScriptedScheduler(refusedArmings = 2)
            scheduler.arm(row)

            val moved = mover(scheduler).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6)))

            assertEquals(0, moved, "a move that did not happen moves nothing")
            assertEquals(
                originalFireAt,
                assertNotNull(repository.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertNull(
                scheduler.armedFor(ReminderId("rem-1"), userId),
                "the alarm that could not be armed again is not there",
            )
        }

    /**
     * A cancellation between the arming and the write repairs the pair.
     *
     * The write never happened, so the row still says the old time, and the alarm that
     * belongs to it is the old one: the replacement is stopped and the old alarm is
     * armed again. The repair runs in a context that cannot be cancelled, because the
     * coroutine that would have run it is gone.
     */
    @Test
    fun `a cancellation between the arming and the write repairs the pair`() =
        runTest {
            val row = reminder(originalFireAt)
            repository.seed(row)
            val writeEntered = CompletableDeferred<Unit>()
            val pausing =
                object : FakeReminderRepository() {
                    override suspend fun upsert(reminder: Reminder): Result<Unit> {
                        writeEntered.complete(Unit)
                        // The write waits here until the coroutine that asked for it is
                        // gone: the move is cancelled between the arming and the write.
                        CompletableDeferred<Unit>().await()
                        return super.upsert(reminder)
                    }
                }
            pausing.seed(row)
            val scheduler = ScriptedScheduler()
            scheduler.arm(row)

            val moving =
                launch { mover(scheduler, pausing).move(task(LocalDate(2026, 3, 4)), task(LocalDate(2026, 3, 6))) }
            writeEntered.await()
            moving.cancel()
            moving.join()

            assertTrue(moving.isCancelled, "the cancellation is the reason the move stopped")
            assertEquals(
                originalFireAt,
                assertNotNull(pausing.get(ReminderId("rem-1"), userId)).fireAt,
                "the row keeps the time it had",
            )
            assertEquals(
                originalFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the alarm that belongs to the row is armed again",
            )
            assertNotEquals(
                shiftedFireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
                "the replacement alarm is not the one that is armed",
            )
        }

    /**
     * A scheduler whose answers a test can script.
     *
     * The armed alarms are a map, so the test can ask which one is armed now — which is
     * the question the row and the alarm have to agree about.
     */
    private class ScriptedScheduler(
        private val cancelOutcome: ReminderCancelOutcome = ReminderCancelOutcome.Cancelled,
        private val cancelFailure: Throwable? = null,
        private val cancelFailureFromCall: Int? = null,
        private val refusedArmings: Int = 0,
    ) : ReminderScheduler {
        override val isSupported: Boolean = true

        private val armed = mutableMapOf<String, Reminder>()

        /** How many times the alarm was asked to stop. */
        private var cancelCalls = 0

        /** Every arming attempt, successful or not. */
        val arms = mutableListOf<Reminder>()

        /** Arms a reminder, as the setup of a test does before the move. */
        fun arm(reminder: Reminder) {
            armed[key(reminder.id, reminder.userId)] = reminder
        }

        /** The alarm that is armed for this reminder now, if any. */
        fun armedFor(
            id: ReminderId,
            userId: UserId,
        ): Reminder? = armed[key(id, userId)]

        override suspend fun schedule(reminder: Reminder) {
            arms += reminder
            if (arms.size <= refusedArmings) {
                error("the alarm could not be armed")
            }
            armed[key(reminder.id, reminder.userId)] = reminder
        }

        override suspend fun cancel(
            id: ReminderId,
            userId: UserId,
        ): ReminderCancelOutcome {
            cancelCalls++
            cancelFailure?.let { throw it }
            if (cancelFailureFromCall != null && cancelCalls >= cancelFailureFromCall) {
                error("the manager did not answer")
            }
            if (cancelOutcome is ReminderCancelOutcome.Cancelled) {
                armed.remove(key(id, userId))
            }
            return cancelOutcome
        }

        override suspend fun cancelByTask(
            taskId: TaskId,
            userId: UserId,
        ): ReminderCancelOutcome = cancelOutcome

        private fun key(
            id: ReminderId,
            userId: UserId,
        ) = "reminder:${userId.value}:${id.value}"
    }
}
