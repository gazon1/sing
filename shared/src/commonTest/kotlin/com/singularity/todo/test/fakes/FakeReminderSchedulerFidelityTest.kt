package com.singularity.todo.test.fakes

import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The scheduler fake has to reproduce the production contract, not a tidier one.
 *
 * ## What was wrong
 *
 * The fake dropped the alarm from its `armed` map whatever the cancellation reported.
 * That made [ReminderCancelOutcome.Unconfirmed] a claim the fake itself contradicted: the
 * outcome says the platform could not confirm that the alarm is gone, and the fake said
 * it was gone all the same. A caller that assumed the alarm was gone therefore passed
 * every test, and the state the outcome exists to report — *the alarm may still be
 * armed* — could never be observed in a test.
 *
 * ## What the fake models now
 *
 * The alarm is removed only on a confirmed cancellation. Everything else is the
 * production shape: an arming that is refused leaves the previous alarm in place, and a
 * replacement can be refused while the first arming succeeded.
 */
@Tag("fast")
class FakeReminderSchedulerFidelityTest {
    private val userId = TestUsers.DEFAULT
    private val reminderId = ReminderId("rem-1")

    private fun reminder(fireAt: Long = 1_000L) =
        Reminder(
            id = reminderId,
            taskId = TaskId("task-1"),
            userId = userId,
            type = ReminderType.Gentle,
            offsetMinutes = -10,
            fireAt = fireAt,
            recurringPattern = null,
        )

    /**
     * The alarm survives an unconfirmed cancellation.
     *
     * This is the whole point of the outcome: the platform did not say the alarm is gone,
     * so the fake must not say it either.
     */
    @Test
    fun `an unconfirmed cancellation leaves the alarm armed`() =
        runTest {
            val scheduler =
                FakeReminderScheduler(
                    cancelOutcome = ReminderCancelOutcome.Unconfirmed("the manager did not answer"),
                )
            scheduler.schedule(reminder())

            val outcome = scheduler.cancel(reminderId, userId)

            assertEquals(ReminderCancelOutcome.Unconfirmed("the manager did not answer"), outcome)
            assertNotNull(
                scheduler.armedFor(reminderId, userId),
                "an unconfirmed cancellation must leave the alarm armed: it may still fire",
            )
        }

    /**
     * A confirmed cancellation does remove the alarm — the fake is not simply keeping
     * everything, which would make the unconfirmed case pass for the wrong reason.
     */
    @Test
    fun `a confirmed cancellation removes the alarm`() =
        runTest {
            val scheduler = FakeReminderScheduler()
            scheduler.schedule(reminder())

            val outcome = scheduler.cancel(reminderId, userId)

            assertEquals(ReminderCancelOutcome.Cancelled, outcome)
            assertNull(scheduler.armedFor(reminderId, userId))
        }

    /**
     * The same rule for the by-task cancellation: it drops every alarm of the task, and
     * it drops them only when the platform confirmed it.
     */
    @Test
    fun `an unconfirmed cancellation by task leaves the alarms armed`() =
        runTest {
            val scheduler =
                FakeReminderScheduler(
                    cancelOutcome = ReminderCancelOutcome.Unconfirmed("the manager did not answer"),
                )
            scheduler.schedule(reminder())

            val outcome = scheduler.cancelByTask(TaskId("task-1"), userId)

            assertEquals(ReminderCancelOutcome.Unconfirmed("the manager did not answer"), outcome)
            assertNotNull(
                scheduler.armedFor(reminderId, userId),
                "the alarms of the task are still believed armed",
            )
        }

    /**
     * The first arming succeeds and the replacement is refused — the failure a real
     * platform produces when it armed the reminder once and then declined the new one.
     *
     * The refusal is deterministic and it is *only* the replacement: a fake that refused
     * every arming could not tell "the replacement was refused" apart from "nothing was
     * ever armed".
     */
    @Test
    fun `the replacement arm can be refused while the first one succeeds`() =
        runTest {
            val scheduler = FakeReminderScheduler(refuseFirstReplacementArm = true)

            scheduler.schedule(reminder(fireAt = 1_000L))
            assertEquals(1, scheduler.scheduled.size, "the first arming succeeds")

            val refusal = runCatching { scheduler.schedule(reminder(fireAt = 2_000L)) }

            assertTrue(refusal.isFailure, "the replacement arm is the one that is refused")
            assertEquals(
                1,
                scheduler.scheduled.size,
                "a refused arm is not an armed alarm",
            )
            assertEquals(
                1_000L,
                assertNotNull(scheduler.armedFor(reminderId, userId)).fireAt,
                "the alarm that was there before the refused replacement is still the one",
            )
        }

    /**
     * The refusal is not permanent: a later arming succeeds, so a compensation that puts
     * the previous alarm back can be exercised.
     */
    @Test
    fun `a later arm succeeds after a refused replacement`() =
        runTest {
            val scheduler = FakeReminderScheduler(refuseFirstReplacementArm = true)
            scheduler.schedule(reminder(fireAt = 1_000L))

            runCatching { scheduler.schedule(reminder(fireAt = 2_000L)) }
            scheduler.schedule(reminder(fireAt = 1_000L))

            assertEquals(1_000L, assertNotNull(scheduler.armedFor(reminderId, userId)).fireAt)
        }

    /**
     * The fake is still the scheduler the port describes: it arms, it cancels, and it
     * reports what it did.
     */
    @Test
    fun `the fake answers the port it stands in for`() =
        runTest {
            val scheduler: ReminderScheduler = FakeReminderScheduler()

            scheduler.schedule(reminder())

            assertTrue(scheduler.isSupported)
            assertEquals(ReminderCancelOutcome.Cancelled, scheduler.cancel(reminderId, userId))
        }
}
