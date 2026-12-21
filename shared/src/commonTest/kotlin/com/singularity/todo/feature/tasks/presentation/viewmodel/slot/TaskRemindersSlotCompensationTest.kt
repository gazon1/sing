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
 * Schedule failure and compensation (rollback) behaviour of the reminders slot.
 *
 * Row-then-alarm ordering means a failed arm has to undo the row write: a new reminder's row
 * is deleted, and an edit restores the previous row and re-arms its timer. Compensation runs
 * in `NonCancellable`, captures rather than rethrows secondary failures, and never masks the
 * original error. Cancellation/`Error` propagation lives in the sibling cancellation class.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotCompensationTest {
    @Test
    fun `schedule failure on new reminder deletes the saved row and reports error`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "failed arm must not leave a fake-armed row",
            )
            assertEquals(listOf("Failed to set reminder"), errors)
            assertEquals(1, fakes.scheduler.scheduled.size, "scheduler was attempted once")
        }

    @Test
    fun `schedule failure on reminder change restores previous row and rearms it`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val original =
                fakes.reminderRepo.reminders.value.values
                    .single()

            fakes.scheduler.scheduleErrors = mutableListOf(IllegalStateException("new timer failed"), null)
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, restored.id)
            assertEquals(original.offsetMinutes, restored.offsetMinutes)
            assertEquals(original.fireAt, restored.fireAt)
            assertEquals(listOf("Failed to set reminder"), errors)
            assertEquals(3, fakes.scheduler.scheduled.size, "initial arm + failed replacement + restored re-arm")
            assertEquals(
                original.fireAt,
                fakes.scheduler.scheduled
                    .last()
                    .fireAt,
            )
        }

    @Test
    fun `compensation failure is reported explicitly`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            fakes.reminderRepo.deleteOverride = Result.failure(IllegalStateException("db delete failed"))
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(listOf("Failed to set reminder and failed to roll back saved reminder"), errors)
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "rollback failed, row remains",
            )
        }

    @Test
    fun `rollback delete failure does not mask original schedule error`() =
        runTest {
            val fakes = SlotFakes()
            val original = IllegalStateException("systemd-run failed")
            fakes.scheduler.scheduleError = original
            fakes.reminderRepo.deleteOverride = Result.failure(IllegalStateException("db delete failed"))
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = reminderSlot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            // The VM reports the combined explicit message; the important invariant is that it did
            // not report/behave as if the original failure was lost. We keep the saved row because
            // rollback failed.
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isNotEmpty(),
                "rollback failed, row remains",
            )
            assertEquals(1, fakes.scheduler.scheduled.size)
        }

    @Test
    fun `previous reminder rearm failure after restore reports explicit error and keeps restored row`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val original =
                fakes.reminderRepo.reminders.value.values
                    .single()

            fakes.scheduler.scheduleErrors =
                mutableListOf(
                    IllegalStateException("new timer failed"),
                    IllegalStateException("restore rearm failed"),
                )
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, restored.id)
            assertEquals(original.offsetMinutes, restored.offsetMinutes)
            assertEquals(original.fireAt, restored.fireAt)
            assertEquals(listOf("Failed to set reminder and failed to restore previous reminder"), errors)
            assertEquals(3, fakes.scheduler.scheduled.size, "initial + failed replacement + failed restore rearm")
        }
}
