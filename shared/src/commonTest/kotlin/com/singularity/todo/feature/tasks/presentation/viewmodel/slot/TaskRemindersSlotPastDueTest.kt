@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.reminders.ReminderNotArmedException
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
 * The past-due refusal gates.
 *
 * A stored row with no future alarm is a lie the UI renders as a live reminder. There are two
 * layers. Early validation refuses a time already past before any write, using the fixed fake
 * clock (`2026-01-15T12:00:00Z`, `SLOT_NOW` in the fixtures; `TEST_TZ` is UTC). That early check
 * is only fast user validation: time can pass between it and the arm, so a raced past-due
 * schedule is refused by the platform scheduler with [ReminderNotArmedException] *after* the
 * row was upserted, and the slot compensates (delete a new row, or restore and re-arm the
 * previous one). The race tests below drive that late refusal with the fake scheduler throwing
 * the same typed exception the real JVM/Android schedulers throw.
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
            // The screen and the repository move together: the slot reads the task from
            // the repository, inside the reminder lock, because a snapshot taken before
            // the wait can describe a due moment that is already gone.
            fakes.showTask(source, task("t1").copy(dueDate = NEAR_DUE_DATE, dueTime = TWELVE_SIXTEEN))
            runCurrent()
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(1, fakes.scheduler.scheduled.size, "a strictly future fireAt must be armed")
        }

    /**
     * The raced arm, new-reminder case.
     *
     * The early pre-write check sees a future fire time (the task is due far ahead of the fixed
     * clock), so the row is upserted and the scheduler is called. The scheduler then refuses as
     * past-due — the same [ReminderNotArmedException] the real JVM/Android schedulers throw when
     * time passes between the check and the arm. The slot must run its existing new-reminder
     * compensation: delete the row, cancel the arm, and report the failure. No real sleep or
     * clock jump is needed; the fake injects the exact refusal the race produces.
     */
    @Test
    fun `a raced past-due arm of a new reminder deletes the row and reports failure`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = reminderSlotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            fakes.scheduler.scheduleError = ReminderNotArmedException("raced past due")

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a raced past-due refusal must roll back the upserted row, not leave a false-active reminder",
            )
            assertEquals(1, fakes.scheduler.scheduled.size, "the arm was attempted once before refusing")
            assertEquals(
                fakes.scheduler.scheduled
                    .single()
                    .id,
                fakes.scheduler.cancelledIds.singleOrNull(),
                "compensation must cancel the same reminder id that failed to arm",
            )
            assertEquals(listOf("Failed to set reminder"), errors)
        }

    /**
     * The raced arm, update/reschedule case.
     *
     * An existing future reminder A is armed first. The user changes the offset; the replacement
     * arm B is refused as raced past-due. The slot must restore the previous row (same id,
     * offset, fire time, user, view and fire metadata) and re-arm A, then report the failure —
     * no false success and no clobbering of the prior reminder. The explicit `null` second
     * schedule result is the successful compensation re-arm of A.
     */
    @Test
    fun `a raced past-due reschedule restores the previous row and re-arms it`() =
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
            assertEquals(-15, original.offsetMinutes)

            fakes.scheduler.scheduleErrors =
                mutableListOf(ReminderNotArmedException("raced past due"), null)

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, restored.id, "the reminder id must remain stable across the rollback")
            assertEquals(original.userId, restored.userId)
            assertEquals(original.offsetMinutes, restored.offsetMinutes)
            assertEquals(original.fireAt, restored.fireAt)
            assertEquals(original.viewId, restored.viewId, "the saved view id must be restored untouched")
            assertEquals(original.lastFiredAt, restored.lastFiredAt, "fire metadata must be restored untouched")

            assertEquals(listOf("Failed to set reminder"), errors)
            assertEquals(
                listOf(-15, -60, -15),
                fakes.scheduler.scheduled.map { it.offsetMinutes },
                "initial arm, refused replacement, then compensation re-arm of the previous reminder",
            )
            assertEquals(
                original.fireAt,
                fakes.scheduler.scheduled
                    .last()
                    .fireAt,
                "the re-armed alarm must carry the restored previous fire time",
            )
        }
}
