package com.singularity.todo.test.helpers

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderArming
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The desktop test scheduler answers from the alarms it holds.
 *
 * The fake used to report `Armed` to every request while arming nothing, so a test could
 * confirm a successful re-arm without a single timer existing. These tests pin the
 * answers to the fake's own state: an alarm that is armed is in [InertReminderScheduler.armed],
 * and an outcome that claims a timer exists has to be backed by one.
 */
@Tag("fast")
class InertReminderSchedulerTest {
    private val userId = UserId("user-1")
    private val taskId = TaskId("task-1")

    private fun reminder(
        id: String = "r1",
        fireAt: Long = 1_000L,
        task: TaskId = taskId,
    ) = Reminder(
        id = ReminderId(id),
        taskId = task,
        userId = userId,
        type = ReminderType.Gentle,
        offsetMinutes = -10,
        fireAt = fireAt,
        recurringPattern = null,
    )

    /** The first arming creates the alarm. */
    @Test
    fun `the first arming creates the alarm`() =
        runTest {
            val scheduler = InertReminderScheduler()

            val outcome = scheduler.ensureArmed(reminder())

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertEquals(
                1_000L,
                scheduler.armed[ReminderId("r1")]?.fireAt,
                "the alarm exists, for this moment",
            )
        }

    /** Arming the same moment again finds the alarm and creates nothing. */
    @Test
    fun `arming the same moment again reports it as already armed`() =
        runTest {
            val scheduler = InertReminderScheduler()
            scheduler.ensureArmed(reminder(fireAt = 1_000L))

            val outcome = scheduler.ensureArmed(reminder(fireAt = 1_000L))

            assertEquals(ReminderArming.Outcome.AlreadyArmed, outcome)
            assertEquals(1, scheduler.armed.size, "the alarm is still the one that was armed")
            assertEquals(1_000L, scheduler.armed[ReminderId("r1")]?.fireAt)
        }

    /** Arming another moment replaces the alarm. */
    @Test
    fun `arming another moment replaces the alarm`() =
        runTest {
            val scheduler = InertReminderScheduler()
            scheduler.ensureArmed(reminder(fireAt = 1_000L))

            val outcome = scheduler.ensureArmed(reminder(fireAt = 2_000L))

            assertEquals(ReminderArming.Outcome.Armed, outcome)
            assertEquals(1, scheduler.armed.size, "the reminder has one alarm, not two")
            assertEquals(
                2_000L,
                scheduler.armed[ReminderId("r1")]?.fireAt,
                "the alarm is armed for the new moment",
            )
        }

    /** Cancelling takes the alarm away. */
    @Test
    fun `cancelling removes the alarm`() =
        runTest {
            val scheduler = InertReminderScheduler()
            scheduler.ensureArmed(reminder())

            scheduler.cancel(ReminderId("r1"), userId)

            assertFalse(scheduler.armed.containsKey(ReminderId("r1")), "the alarm is gone")
        }

    /** Cancelling an alarm that is not there is a successful no-op, not a failure. */
    @Test
    fun `cancelling an alarm that is not there changes nothing`() =
        runTest {
            val scheduler = InertReminderScheduler()

            scheduler.cancel(ReminderId("r1"), userId)
            scheduler.cancelByTask(taskId, userId)

            assertTrue(scheduler.armed.isEmpty(), "nothing was armed, so nothing is left")
            assertNull(scheduler.armed[ReminderId("r1")])
        }

    /** Cancelling by task takes away the alarms of that task and only of that task. */
    @Test
    fun `cancelling by task takes away the alarms of that task`() =
        runTest {
            val scheduler = InertReminderScheduler()
            scheduler.ensureArmed(reminder(id = "r1", task = taskId))
            scheduler.ensureArmed(reminder(id = "r2", task = TaskId("task-2")))

            scheduler.cancelByTask(taskId, userId)

            assertFalse(scheduler.armed.containsKey(ReminderId("r1")), "the task's alarm is gone")
            assertTrue(scheduler.armed.containsKey(ReminderId("r2")), "another task's alarm stays")
        }
}
