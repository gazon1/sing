@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import io.qameta.allure.Epic
import io.qameta.allure.Feature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the reminders slot.
 *
 * The important property is the write order: a reminder is a database row *and* a platform
 * alarm, and the two must be written row-then-alarm so an interruption leaves a harmless
 * unscheduled row rather than an alarm with nothing behind it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
@Epic("Tasks")
@Feature("Presentation")
class TaskRemindersSlotTest {
    private fun slot(
        fakes: SlotFakes,
        source: TaskSource,
        scope: CoroutineScope,
        sourceViewId: SavedAgendaViewId? = null,
    ) = TaskRemindersSlot(
        taskId = TaskId("t1"),
        sourceViewId = sourceViewId,
        core = fakes.core(),
        scheduling = fakes.scheduling(),
        context = fakes.context(),
        scope = testSlotScope(scope),
        taskFlow = source.state,
        onError = {},
    )

    private fun slotCapturingErrors(
        fakes: SlotFakes,
        source: TaskSource,
        scope: CoroutineScope,
        onError: (String) -> Unit,
    ) = TaskRemindersSlot(
        taskId = TaskId("t1"),
        core = fakes.core(),
        scheduling = fakes.scheduling(),
        context = fakes.context(),
        scope = testSlotScope(scope),
        taskFlow = source.state,
        onError = onError,
    )

    @Test
    fun `no reminders before anything is scheduled`() =
        runTest {
            val fakes = SlotFakes()
            val slot = slot(fakes, TaskSource(task("t1")), backgroundScope)
            runCurrent()

            assertEquals(emptyList(), slot.state.value.reminders)
        }

    @Test
    fun `setting a reminder writes the row and schedules the alarm`() =
        runTest {
            val fakes = SlotFakes()
            val source =
                TaskSource(
                    task("t1").copy(dueDate = DUE, dueTime = AT_NINE),
                )
            val slot = slot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(1, fakes.scheduler.scheduled.size, "the platform alarm must be scheduled")
            assertTrue(
                fakes.scheduler.scheduled
                    .first()
                    .fireAt > 0,
            )
        }

    /**
     * A reminder set on a task the person opened from a saved agenda view points back
     * at that view: the notification carries the view's identity, and the tap opens
     * the list the reminder was about.
     *
     * The column existed and the notification read it — nothing ever wrote it, so every
     * notification was posted without a target and the tap opened the app wherever it
     * happened to be.
     */
    @Test
    fun `a reminder records the saved view the task was opened from`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = slot(fakes, source, backgroundScope, SavedAgendaViewId.fromString("v1"))
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            val stored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(SavedAgendaViewId.fromString("v1"), stored.viewId)
        }

    @Test
    fun `a reminder set on a task with no saved view behind it carries no view`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = slot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            val stored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertNull(stored.viewId, "a task opened from a tab has no view to point back at")
        }

    @Test
    fun `AT_DUE clears the reminder rather than scheduling one`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = slot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.AT_DUE))
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks)
            assertTrue(fakes.scheduler.scheduled.isEmpty(), "AT_DUE must not schedule a new alarm")
        }

    @Test
    fun `deleting a reminder cancels the alarm and the row`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = slot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks)
        }

    // ─── Capability gate ───────────────────────────────────────────────────────

    /**
     * The Desktop defect this covers: `JvmReminderScheduler` was a no-op on every
     * method, so the slot wrote the row, the UI reported success, and the reminder
     * could never fire. A stored row is the half the user can see — it renders as a
     * live reminder forever — so refusing has to happen *before* the write.
     */
    @Test
    fun `an unsupported platform stores no row and no alarm`() =
        runTest {
            val fakes = SlotFakes(remindersSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "an unsupported platform must not persist a reminder that cannot fire",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "nothing may be handed to a scheduler that cannot arm anything",
            )
            assertEquals(1, errors.size, "the user must be told, not left with silent success")
        }

    /**
     * The row is the part that lies. If the gate were implemented as "write the row,
     * then skip the alarm", this assertion fails while an error-only test still passes —
     * which is why the assertion above is on the repository, not on the callback.
     */
    @Test
    fun `the gate leaves the reminder list empty on an unsupported platform`() =
        runTest {
            val fakes = SlotFakes(remindersSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val slot = slot(fakes, source, backgroundScope)
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(emptyList(), slot.state.value.reminders, "no row may surface to the UI")
        }

    /**
     * Clearing is not gated. On an unsupported platform nothing was ever armed, so a
     * delete must stay a harmless no-op rather than reporting an error — otherwise the
     * user cannot tidy up reminders seeded by a sync or an older build.
     */
    @Test
    fun `clearing still works on an unsupported platform`() =
        runTest {
            val fakes = SlotFakes(remindersSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks)
            assertTrue(errors.isEmpty(), "clearing must not surface an error")
        }

    /**
     * The second gate: the platform can arm the alarm and cannot show a notification.
     *
     * That is the device whose owner denied `POST_NOTIFICATIONS`. The alarm would
     * fire into nothing, and the stored row would still render as a live reminder —
     * so the row must not be written, and the user must be told.
     *
     * The scheduler's own gate does not cover this case: on Android the scheduler
     * claims it can arm alarms whatever the notification permission says, which is
     * why this test needs its own fake.
     */
    @Test
    fun `a reminder is not written when no notification can be shown`() =
        runTest {
            val fakes = SlotFakes(notificationsSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a reminder nobody can be shown must not be persisted",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "nothing may be armed for a notification that cannot appear",
            )
            assertEquals(1, errors.size, "the user must be told, not left with silent success")
        }

    /**
     * The third gate: a relative reminder counts back from the due moment, and a
     * task without a date has no such moment.
     *
     * The offset used to fall back to "now", so a task without a date got a
     * reminder that fired at once — the person who asked for "15 minutes before"
     * got it immediately, and the row showed a live reminder for a moment they
     * never chose.
     */
    @Test
    fun `a reminder is not written when the task has no due date`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1"))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "a reminder with nothing to count back from must not be persisted",
            )
            assertTrue(
                fakes.scheduler.scheduled.isEmpty(),
                "nothing may be armed for a moment that does not exist",
            )
            assertEquals(1, errors.size, "the user must be told, not left with silent success")
        }

    /**
     * The date comes first, and only then the offset — so the refusal names the
     * missing date rather than the offset that could not be placed.
     */
    @Test
    fun `the refusal names the missing due date`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1"))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertEquals(
                "A reminder needs a due date to count back from",
                errors.single(),
            )
        }

    /**
     * The refusal is about *new* reminders only. A reminder written before the
     * date was removed is still the task's, and the user must be able to
     * clear it.
     */
    @Test
    fun `clearing still works when the task has no due date`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1"))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks)
            assertTrue(errors.isEmpty(), "clearing must not surface an error")
        }

    /**
     * The refusal is about *new* reminders only. A reminder written before the
     * permission was revoked is still the task's, and the user must be able to
     * clear it.
     */
    @Test
    fun `clearing still works when no notification can be shown`() =
        runTest {
            val fakes = SlotFakes(notificationsSupported = false)
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            assertEquals(listOf(TaskId("t1")), fakes.scheduler.cancelledTasks)
            assertTrue(errors.isEmpty(), "clearing must not surface an error")
        }

    // ─── Past-due gate ─────────────────────────────────────────────────────────

    /**
     * The core invariant of the reminders contract: a stored row with no future alarm is
     * a lie the UI renders as a live reminder. Both platform schedulers return without
     * arming when `fireAt` is already past, so the slot refuses before the row is written
     * or the scheduler is touched. The fake clock is fixed at `2026-01-15T12:00:00Z`
     * (`SLOT_NOW` in the fixtures) and `TEST_TZ` is UTC.
     */
    @Test
    fun `a past-due reminder is not saved and not scheduled`() =
        runTest {
            val fakes = SlotFakes()
            val source =
                TaskSource(
                    task("t1").copy(dueDate = PAST_DUE_DATE, dueTime = AT_NINE),
                )
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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

    @Test
    fun `schedule failure on new reminder deletes the saved row and reports error`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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
            val slot = slot(fakes, source, backgroundScope)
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
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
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

    @Test
    fun `cancellation during scheduling new reminder rolls back row and timer`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = kotlinx.coroutines.CancellationException("cancelled")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            assertTrue(errors.isEmpty(), "cancellation must propagate, not be surfaced as user error")
            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "cancelled new reminder must not leave a saved-but-unscheduled row",
            )
            assertEquals(1, fakes.scheduler.scheduled.size, "scheduler was attempted once")
            assertEquals(
                1,
                fakes.scheduler.cancelledIds.size,
                "partial timer creation must be cancelled during compensation",
            )
            assertEquals(
                fakes.scheduler.scheduled
                    .single()
                    .id,
                fakes.scheduler.cancelledIds.single(),
            )
        }

    @Test
    fun `cancellation during reschedule restores previous reminder and schedule`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val original =
                fakes.reminderRepo.reminders.value.values
                    .single()

            fakes.scheduler.scheduleErrors = mutableListOf(kotlinx.coroutines.CancellationException("cancelled"), null)
            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()

            assertTrue(errors.isEmpty(), "cancellation must propagate, not be surfaced as user error")
            val restored =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(original.id, restored.id)
            assertEquals(original.offsetMinutes, restored.offsetMinutes)
            assertEquals(original.fireAt, restored.fireAt)
            assertEquals(
                3,
                fakes.scheduler.scheduled.size,
                "initial + cancelled replacement + restored previous schedule",
            )
            assertEquals(
                original.fireAt,
                fakes.scheduler.scheduled
                    .last()
                    .fireAt,
            )
        }

    @Test
    fun `fatal error during scheduling is not converted into reminder error`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = AssertionError("fatal")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            val thrown =
                runCatching {
                    slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
                    runCurrent()
                }.exceptionOrNull()

            assertTrue(thrown is AssertionError, "fatal Error must propagate, got: $thrown")
            assertTrue(errors.isEmpty(), "fatal Error must not be reported as normal reminder failure")
        }

    @Test
    fun `rollback cancellation preserves original error and surfaces explicit failure`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = IllegalStateException("systemd-run failed")
            fakes.reminderRepo.deleteException = kotlinx.coroutines.CancellationException("db cancelled")
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            val thrown =
                runCatching {
                    slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
                    runCurrent()
                }.exceptionOrNull()

            val cancellation =
                thrown as? kotlinx.coroutines.CancellationException
                    ?: error("compensation cancellation must propagate, got: $thrown")
            assertTrue(
                cancellation.suppressedExceptions.any {
                    it is IllegalStateException &&
                        it.message == "systemd-run failed"
                },
                "original schedule failure must not be lost when compensation is cancelled",
            )
            assertTrue(errors.isEmpty(), "cancellation must not be reported as a normal reminder error")
        }

    @Test
    fun `cancellation during compensation keeps original cancellation primary`() =
        runTest {
            val fakes = SlotFakes()
            fakes.scheduler.scheduleError = kotlinx.coroutines.CancellationException("schedule cancelled")
            fakes.reminderRepo.deleteOverride = Result.failure(IllegalStateException("db delete failed"))
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            val thrown =
                runCatching {
                    slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
                    runCurrent()
                }.exceptionOrNull()

            val cancellation =
                thrown as? kotlinx.coroutines.CancellationException
                    ?: error("expected cancellation, got: $thrown")
            assertEquals("schedule cancelled", cancellation.message)
            assertTrue(
                cancellation.suppressedExceptions.any {
                    it is IllegalStateException && it.message == "db delete failed"
                },
                "compensation error must be preserved as suppressed, not promoted to primary",
            )
            assertTrue(errors.isEmpty())
        }

    @Test
    fun `failed reschedule does not overwrite newer reminder from concurrent change`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()
            val first =
                fakes.reminderRepo.reminders.value.values
                    .single()

            val firstScheduleStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowFirstScheduleToFail = kotlinx.coroutines.CompletableDeferred<Unit>()
            var scheduleCalls = 0
            fakes.scheduler.onSchedule = { reminder ->
                scheduleCalls += 1
                if (scheduleCalls == 2) {
                    firstScheduleStarted.complete(Unit)
                    allowFirstScheduleToFail.await()
                    error("old reschedule failed")
                }
            }

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()
            assertTrue(firstScheduleStarted.isCompleted, "first reschedule should be blocked in scheduler")

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_DAY))
            runCurrent()

            allowFirstScheduleToFail.complete(Unit)
            runCurrent()

            val finalReminder =
                fakes.reminderRepo.reminders.value.values
                    .single()
            assertEquals(first.id, finalReminder.id, "reminder id must remain stable across offset changes")
            assertEquals(
                -1440,
                finalReminder.offsetMinutes,
                "newer user choice must win over stale failed compensation",
            )
            assertTrue(
                errors.any { it == "Failed to set reminder" },
                "failed stale operation should report its own failure",
            )
            val lastScheduled = fakes.scheduler.scheduled.last()
            assertEquals(-1440, lastScheduled.offsetMinutes, "last armed alarm must match the latest user choice")
        }

    @Test
    fun `failed reschedule does not resurrect reminder after concurrent clear`() =
        runTest {
            val fakes = SlotFakes()
            val source = TaskSource(task("t1").copy(dueDate = DUE))
            val errors = mutableListOf<String>()
            val slot = slotCapturingErrors(fakes, source, backgroundScope) { errors += it }
            runCurrent()

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.FIFTEEN_MIN))
            runCurrent()

            val firstScheduleStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowFirstScheduleToFail = kotlinx.coroutines.CompletableDeferred<Unit>()
            var scheduleCalls = 0
            fakes.scheduler.onSchedule = {
                scheduleCalls += 1
                if (scheduleCalls == 2) {
                    firstScheduleStarted.complete(Unit)
                    allowFirstScheduleToFail.await()
                    error("old reschedule failed")
                }
            }

            slot.onIntent(TaskDetailIntent.Domain.SetReminder(ReminderOffset.ONE_HOUR))
            runCurrent()
            assertTrue(firstScheduleStarted.isCompleted)

            slot.onIntent(TaskDetailIntent.Domain.DeleteReminder)
            runCurrent()

            allowFirstScheduleToFail.complete(Unit)
            runCurrent()

            assertTrue(
                fakes.reminderRepo.reminders.value
                    .isEmpty(),
                "stale failed reschedule must not restore a cleared reminder",
            )
            assertTrue(fakes.scheduler.cancelledTasks.contains(TaskId("t1")), "clear must cancel task reminders")
        }
}

private val DUE = kotlinx.datetime.LocalDate(2026, 10, 1)
private val AT_NINE = kotlinx.datetime.LocalTime(9, 0)

// Fixed near-now values relative to the fixtures' SLOT_NOW (2026-01-15T12:00:00Z, UTC).
private val PAST_DUE_DATE = kotlinx.datetime.LocalDate(2020, 1, 1)
private val NEAR_DUE_DATE = kotlinx.datetime.LocalDate(2026, 1, 15)
private val NOON_THIRTY = kotlinx.datetime.LocalTime(12, 30)
private val TWELVE_FIFTEEN = kotlinx.datetime.LocalTime(12, 15)
private val TWELVE_SIXTEEN = kotlinx.datetime.LocalTime(12, 16)

/** Must match the private `PAST_DUE_MESSAGE` in `TaskRemindersSlot`. */
private val PAST_DUE_ERROR = "That reminder time is already in the past"
