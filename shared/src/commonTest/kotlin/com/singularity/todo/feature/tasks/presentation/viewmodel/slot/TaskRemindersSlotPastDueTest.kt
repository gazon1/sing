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
 * The past-due refusal gate.
 *
 * A stored row with no future alarm is a lie the UI renders as a live reminder. Both platform
 * schedulers return without arming when `fireAt` is already past, so the slot refuses before
 * the row is written or the scheduler is touched. The fake clock is fixed at
 * `2026-01-15T12:00:00Z` (`SLOT_NOW` in the fixtures) and `TEST_TZ` is UTC.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotPastDueTest {
    @Test
    fun `a past-due reminder is not saved and not scheduled`() =
        runTest {
            val fakes = SlotFakes()
            val source =
                TaskSource(
                    task("t1").copy(dueDate = PAST_DUE_DATE, dueTime = AT_NINE),
                )
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a reminder whose fire time has already passed must not be persisted",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "nothing may be handed to the scheduler for a past-due reminder",
            )
            assertEquals(listOf(PAST_DUE_ERROR), errors)
        }

    /**
     * Changing an existing reminder to a past-due time is refused atomically: the previous
     * row and its armed timer are left exactly as they were. The guard runs before the
     * existing row is even read, so no upsert, delete or scheduler call can partially
     * apply the rejected edit.
     *
     * Due 12:30 UTC against the fixed clock at 12:00 UTC: 15 minutes before is still the
     * future (12:15), one hour before is already past (11:30).
     */
    @Test
    fun `changing a reminder to a past-due time keeps the existing row and timer`() =
        runTest {
            val fakes = SlotFakes()
            val source =
                TaskSource(
                    task("t1").copy(dueDate = NEAR_DUE_DATE, dueTime = NOON_THIRTY),
                )
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val original =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(-15, original.offsetMinutes)

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            val unchanged =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, unchanged.id, "the reminder id must not change on an offset edit")
            assertEquals(original.offsetMinutes, unchanged.offsetMinutes)
            assertEquals(original.fireAt, unchanged.fireAt)
            assertEquals(original.userId, unchanged.userId)
            assertEquals(1, fakes.scheduler.scheduled.size, "the rejected edit must not reach the scheduler again")
            assertTrue(fakes.scheduler.cancelledIds.isEmpty(), "the old timer must be left armed")
            assertEquals(listOf(PAST_DUE_ERROR), errors)
        }

    /**
     * The boundary is inclusive on "already due": `fireAt == now` is refused (it cannot arm
     * a future timer), while a strictly future `fireAt` is allowed.
     */
    @Test
    fun `past-due boundary refuses fireAt equal to now and allows a future one`() =
        runTest {
            val fakes = SlotFakes()
            val source =
                TaskSource(
                    task("t1").copy(dueDate = NEAR_DUE_DATE, dueTime = TWELVE_FIFTEEN),
                )
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            // 12:15 due, 15 minutes before -> 12:00, exactly the fake clock's now: refused (<=).
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(fakes.scheduler.scheduled.isEmpty(), "fireAt == now must be refused")
            assertEquals(listOf(PAST_DUE_ERROR), errors)

            // One minute later the same offset lands strictly in the future: allowed.
            source.emit(task("t1").copy(dueDate = NEAR_DUE_DATE, dueTime = TWELVE_SIXTEEN))
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(1, fakes.scheduler.scheduled.size, "a strictly future fireAt must be armed")
        }
}
