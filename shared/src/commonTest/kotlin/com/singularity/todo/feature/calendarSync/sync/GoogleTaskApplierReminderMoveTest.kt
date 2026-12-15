package com.singularity.todo.feature.calendarSync.sync

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ids.UuidIdGenerator
import com.singularity.todo.feature.calendarSync.domain.logic.FieldOutcome
import com.singularity.todo.feature.calendarSync.domain.logic.MergeResult
import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEvent
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventId
import com.singularity.todo.feature.calendarSync.domain.model.GoogleEventStatus
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReminderRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testTask
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * What a Google move of a reminder leaves behind when it is interrupted or contended.
 *
 * A move is two acts on two halves of one reminder: the row in the database and the
 * alarm in the OS. They have to agree, and there are two ways for them to stop
 * agreeing — the move is interrupted between the two acts, and the move is interrupted
 * by somebody else changing the same reminder.
 *
 * Both are silent when they happen: a row that names a moment no alarm will fire is a
 * reminder that never arrives, and a live alarm over a row that says something else
 * delivers the reminder at a moment the user never picked.
 */
@Tag("fast")
class GoogleTaskApplierReminderMoveTest {
    private val t0 = Instant.fromEpochMilliseconds(1_700_000_000_000)
    private val clock = MutableClock(t0)
    private val utc = TimeZone.UTC
    private val userId = TestUsers.DEFAULT

    private val db = FakeAppDatabase()
    private val taskRepo = FakeTaskRepository()
    private val reminders = FakeReminderRepository()

    /**
     * The lock every reminder change takes.
     *
     * One instance for the whole test class, as in production: the point of these tests
     * is that the *same* lock the task detail screen takes is the one the sync waits
     * for.
     */
    private val coordinator = ReminderMutationCoordinator()

    private val noon = LocalDateTime(2026, 3, 4, 12, 0).toInstant(utc)
    private val twoDaysLater = LocalDateTime(2026, 3, 6, 12, 0).toInstant(utc)

    private fun applier(scheduler: ReminderScheduler) =
        GoogleTaskApplier(
            taskRepository = taskRepo,
            reminderRepository = reminders,
            reminderMutationCoordinator = coordinator,
            reminderScheduler = scheduler,
            shadowDao = db.googleEventShadowDao(),
            importDao = db.calendarImportEventDao(),
            userId = userId,
            clock = clock,
            idGenerator = UuidIdGenerator,
            timeZone = { utc },
        )

    private fun task(dueDate: LocalDate = LocalDate(2026, 3, 4)) =
        testTask(
            id = TaskId("task-1"),
            title = "Dentist",
            dueDate = dueDate,
            dueTime = LocalTime(12, 0),
            userId = userId,
        )

    private fun reminder(
        fireAt: Long,
        offsetMinutes: Int = -10,
    ) = Reminder(
        id = ReminderId("rem-1"),
        taskId = TaskId("task-1"),
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = offsetMinutes,
        fireAt = fireAt,
        recurringPattern = null,
    )

    /** The merge that moves the task two days later. */
    private fun moveMerge() =
        MergeResult(
            eventId = GoogleEventId("evt-1"),
            fields =
                listOf(
                    FieldOutcome.NoOp,
                    FieldOutcome.NoOp,
                    FieldOutcome.ApplyToTask(EventBoundary.Moment(twoDaysLater)),
                    FieldOutcome.NoOp,
                    FieldOutcome.NoOp,
                    FieldOutcome.NoOp,
                ),
            hasConflict = false,
        )

    private fun movedEvent() =
        GoogleEvent(
            id = GoogleEventId("evt-1"),
            calendarId = "primary",
            title = "Dentist",
            description = null,
            startsAt = EventBoundary.Moment(twoDaysLater),
            endsAt = null,
            location = null,
            recurrenceRule = null,
            status = GoogleEventStatus.Confirmed,
            etag = "etag-1",
            updatedAt = null,
            taskId = null,
        )

    /** Applies the move, which is what every test here is about. */
    private suspend fun move(scheduler: ReminderScheduler): GoogleTaskApplier.ApplyResult =
        applier(scheduler).applyRemoteChange(TaskId("task-1"), moveMerge(), movedEvent())

    // ─── A move that is cancelled ─────────────────────────────────────────

    @Test
    fun `a cancellation while the replacement is armed leaves the row and the alarm where they were`() =
        runTest {
            // The first arming is the one the test does itself; the second is the
            // replacement the move tries to arm, and that is where the sync is cancelled.
            val scheduler = ScriptedScheduler(cancelOnArm = 2)
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 600_000)
            reminders.seed(row)
            scheduler.schedule(row)

            val cancellation = assertFailsWith<CancellationException> { move(scheduler) }

            // The cancellation is the reason the import stopped — not an ordinary
            // failure, and not something the import swallowed.
            assertTrue(
                cancellation.suppressedExceptions.isEmpty(),
                "the repair succeeded, so there is nothing to report as suppressed",
            )
            // The row keeps the time it had, and the alarm that belongs to it is armed
            // again: the two agree, and the reminder the user set up still fires.
            assertEquals(row.fireAt, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)
            assertEquals(
                row.fireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
            )
        }

    @Test
    fun `a cancellation while the row is written leaves the row and the alarm where they were`() =
        runTest {
            val scheduler = ScriptedScheduler()
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 600_000)
            reminders.seed(row)
            scheduler.schedule(row)
            // The write fails before it commits.
            reminders.upsertException = CancellationException("the sync was cancelled")

            assertFailsWith<CancellationException> { move(scheduler) }

            assertEquals(row.fireAt, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)
            assertEquals(
                row.fireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
            )
        }

    @Test
    fun `a cancellation after the row was committed leaves the new row and its alarm`() =
        runTest {
            // A cancelled write is not a write that did not happen: the row may have
            // committed before the cancellation reached the caller.
            val scheduler = ScriptedScheduler()
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 600_000)
            reminders.seed(row)
            scheduler.schedule(row)
            reminders.upsertCommitsThenThrows = CancellationException("the sync was cancelled")

            assertFailsWith<CancellationException> { move(scheduler) }

            val shifted = noon.toEpochMilliseconds() + 2 * 86_400_000 - 600_000
            assertEquals(shifted, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)
            assertEquals(
                shifted,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
            )
        }

    @Test
    fun `a repair that failed is reported on the cancellation without replacing it`() =
        runTest {
            // The replacement is cancelled, and the repair that follows cannot arm the
            // alarm either.
            val scheduler = ScriptedScheduler(cancelOnArm = 2, failOnArm = 3)
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 600_000)
            reminders.seed(row)
            scheduler.schedule(row)

            val cancellation = assertFailsWith<CancellationException> { move(scheduler) }

            // The cancellation stays the reason the import stopped; the failed repair is
            // a fact about the repair.
            assertEquals(1, cancellation.suppressedExceptions.size)
            assertTrue(
                cancellation.suppressedExceptions.first().rootCause() is IllegalStateException,
                "the repair's own failure is what is reported",
            )
            // The row is still the user's row — the repair failed to arm an alarm for
            // it, but it did not rewrite it.
            assertEquals(row.fireAt, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)
        }

    // ─── A move that is contended ─────────────────────────────────────────

    @Test
    fun `the move waits for the lock the task detail screen takes`() =
        runTest {
            val scheduler = ScriptedScheduler()
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 600_000)
            reminders.seed(row)
            scheduler.schedule(row)

            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                launch {
                    coordinator.mutate {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()

            var result: GoogleTaskApplier.ApplyResult? = null
            val mover = launch { result = move(scheduler) }
            runCurrent()

            // The sync is blocked on the lock: neither the task nor the reminder moved.
            assertNull(result)
            assertEquals(LocalDate(2026, 3, 4), assertNotNull(taskRepo.get(TaskId("task-1"))).dueDate)
            assertEquals(row.fireAt, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)

            release.complete(Unit)
            holder.join()
            mover.join()

            assertEquals(1, result?.remindersMoved)
            val shifted = noon.toEpochMilliseconds() + 2 * 86_400_000 - 600_000
            assertEquals(shifted, assertNotNull(reminders.get(ReminderId("rem-1"))).fireAt)
            assertEquals(
                shifted,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
            )
        }

    @Test
    fun `a reminder the user re-based keeps its offset when the task moves`() =
        runTest {
            // The user picked "30 minutes before" after the task had already been
            // rescheduled once; the row says so, and the move has to keep saying so.
            val scheduler = ScriptedScheduler()
            taskRepo.seed(task())
            val row = reminder(fireAt = noon.toEpochMilliseconds() - 1_800_000, offsetMinutes = -30)
            reminders.seed(row)
            scheduler.schedule(row)

            val result = move(scheduler)

            assertEquals(1, result.remindersMoved)
            val moved = assertNotNull(reminders.get(ReminderId("rem-1")))
            assertEquals(-30, moved.offsetMinutes)
            assertEquals(twoDaysLater.toEpochMilliseconds() - 1_800_000, moved.fireAt)
            assertEquals(
                moved.fireAt,
                assertNotNull(scheduler.armedFor(ReminderId("rem-1"), userId)).fireAt,
            )
        }

    /**
     * A scheduler that can be told to fail on a given arming.
     *
     * The arming that fails is counted, not named, because the shape of these tests is
     * "the second arming is cancelled" — the first one is the test arming the alarm it
     * then expects to be restored.
     */
    private class ScriptedScheduler(private val cancelOnArm: Int? = null, private val failOnArm: Int? = null) :
        ReminderScheduler {
        override val isSupported: Boolean = true

        private val armed = mutableMapOf<String, Reminder>()

        /** Every arming attempt, successful or not. */
        val arms = mutableListOf<Reminder>()

        override suspend fun schedule(reminder: Reminder) {
            arms += reminder
            when (arms.size) {
                cancelOnArm -> throw CancellationException("the sync was cancelled")
                failOnArm -> throw IllegalStateException("the alarm could not be armed (test)")
            }
            armed[key(reminder.id, reminder.userId)] = reminder
        }

        override suspend fun cancel(
            id: ReminderId,
            userId: UserId,
        ): ReminderCancelOutcome {
            armed.remove(key(id, userId))
            return ReminderCancelOutcome.Cancelled
        }

        override suspend fun cancelByTask(
            taskId: TaskId,
            userId: UserId,
        ): ReminderCancelOutcome {
            armed.entries.removeAll { it.value.taskId == taskId && it.value.userId == userId }
            return ReminderCancelOutcome.Cancelled
        }

        fun armedFor(
            id: ReminderId,
            userId: UserId,
        ): Reminder? = armed[key(id, userId)]

        private fun key(
            id: ReminderId,
            userId: UserId,
        ) = "reminder:${userId.value}:${id.value}"
    }

    /** The throwable at the bottom of a cause chain — what actually went wrong. */
    private fun Throwable.rootCause(): Throwable = generateSequence(this) { it.cause }.last()
}
