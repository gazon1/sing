@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The message a refusal carries.
 *
 * A refusal the user cannot read is a refusal the user cannot act on: a plain failure says
 * that something broke, while the two refusals the platform can actually name — this
 * desktop cannot schedule reminders, and notifications are off — say what to do about it.
 * The scheduler's capability is the *conjunction* of the two halves, so the half that is
 * missing has to be identified before the message is chosen: otherwise a host whose
 * notifications are off is told that its desktop cannot schedule reminders.
 *
 * The refusal can also arrive after the capability gate has already let the write through:
 * a Desktop whose systemd user manager goes away between the gate and the arm refuses the
 * alarm for exactly that reason, and the message has to name it there too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotRefusalMessageTest {
    /**
     * A host with no notification daemon is told that, not that its desktop cannot
     * schedule reminders: the scheduling half is intact, and the permission is the thing
     * the user can act on.
     */
    @Test
    fun `a reminder that cannot be shown names the notifications, not the desktop`() =
        runTest {
            val fakes = SlotFakes(remindersSupported = false, notificationsSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(listOf(NOTIFICATIONS_OFF_ERROR), errors)
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a refused reminder must not leave a row behind",
            )
        }

    /**
     * A host whose user manager does not answer is told that, because the scheduling half
     * is the one that is missing.
     */
    @Test
    fun `a reminder that cannot be armed names the desktop limitation`() =
        runTest {
            val fakes = SlotFakes(remindersSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(listOf(UNSUPPORTED_ERROR), errors)
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a refused reminder must not leave a row behind",
            )
        }

    /**
     * The manager that went away between the gate and the arm.
     *
     * The gate let the write through — the manager was answering a moment earlier — and the
     * arm was refused afterwards. The refusal is the capability, and the message has to say
     * so: the row was rolled back, and the user is told about the environment rather than
     * about something that went wrong with their reminder.
     */
    @Test
    fun `a reminder refused after the manager went away names the desktop limitation`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            // The manager stops answering while the arm is in flight.
            fakes.scheduler.onSchedule = { fakes.scheduler.isSupported = false }
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(listOf(UNSUPPORTED_ERROR), errors)
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "the failed arm must roll the row back",
            )
        }

    /**
     * A failure the platform cannot name keeps the ordinary message: the slot must not
     * dress an unknown cause up as an environment limitation the user cannot check.
     */
    @Test
    fun `a failure on a healthy platform keeps the ordinary message`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(listOf("Failed to set reminder"), errors)
        }
}
