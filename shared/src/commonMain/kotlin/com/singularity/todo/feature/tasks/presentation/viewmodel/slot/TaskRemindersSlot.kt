package com.singularity.todo.feature.tasks.presentation.viewmodel.slot

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.ui.featureSlot.FeatureSlot
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderId
import com.singularity.todo.feature.reminders.ReminderType
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskRemindersIntent
import com.singularity.todo.feature.tasks.domain.util.dueInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reminders for the task, including the platform alarm that fires them.
 *
 * A reminder only exists if two writes agree: the row in the database and the alarm in
 * `ReminderScheduler`. Setting one writes the row then schedules the alarm; clearing one
 * cancels the alarm then drops the row. Doing it in that order means a crash between the
 * two leaves a harmless orphan (an unscheduled row) rather than an alarm that fires with
 * nothing behind it.
 *
 * [ReminderOffset.AT_DUE] is the "no reminder" selection rather than a fire time — it maps
 * to clearing, which is why it is handled as a distinct branch.
 *
 * ## The task is read inside the lock, and from the repository
 *
 * A reminder is computed from the task's due moment, so the task is read when the
 * reminder is written — not before. The screen's task flow is a snapshot of a load that
 * happened when the screen opened, and it can be older than the task: a calendar sync can
 * move the task while this coroutine waits for the reminder lock, and a reminder computed
 * from the stale snapshot would count back from a due moment the task no longer has. The
 * lock serializes the owners; it does not refresh a value that was read before it was
 * taken. So the row is read from the repository inside the lock, and everything the
 * reminder is derived from — the due date, the previous reminder, the write, the alarm —
 * is read and written against that one snapshot.
 */
class TaskRemindersSlot(
    private val taskId: TaskId,
    /**
     * The saved agenda view the task was opened from, when there was one.
     *
     * It is written onto the reminder, and the reminder's notification carries it as
     * the tap target: the person who sets a reminder from a saved view expects the
     * notification to bring them back to that view.
     */
    private val sourceViewId: SavedAgendaViewId? = null,
    private val core: TaskCoreDeps,
    private val scheduling: TaskSchedulingDeps,
    private val context: TaskContextDeps,
    private val scope: CoroutineScope,
    private val onError: (String) -> Unit,
) : FeatureSlot<TaskRemindersState, TaskRemindersIntent> {
    private companion object {
        /**
         * Shown instead of silently accepting the reminder.
         *
         * Desktop reminders are scheduled by a systemd user session; on a host that has
         * none — or whose manager stopped answering — the scheduler reports unsupported
         * and this message is shown. It names "this desktop" so the user knows it is an
         * environment limitation, not a malformed task.
         */
        const val UNSUPPORTED_MESSAGE =
            "Reminders are not available on this desktop (requires a systemd user session and notification support)."

        /**
         * Shown when no notification can appear.
         *
         * The same shape as [UNSUPPORTED_MESSAGE]: a plain message, read at the
         * point of refusal. It is not a resource string on purpose — the read of
         * a compose resource hops to another dispatcher, which takes the
         * refusal off the clock the slot tests settle on, and a refusal the
         * tests cannot see is a refusal nothing can pin down.
         *
         * It is checked **before** [UNSUPPORTED_MESSAGE], because the scheduler's own
         * capability is the conjunction of the two halves: a host whose notifications
         * are off cannot arm a reminder that would be seen either, and telling such a
         * user that their desktop cannot schedule reminders hides the cause they can
         * actually act on.
         *
         * The localized half of this fact lives where the user reads it: the
         * reminder sheet shows its own "notifications are off" notice, with the
         * ways out, before the user can pick an offset.
         */
        const val NOTIFICATIONS_OFF_MESSAGE = "A reminder needs notifications to be on"

        /**
         * Shown when the reminder cannot be created because the task has no due
         * date.
         *
         * The offset counts back from the due moment, and a task without a date
         * has no such moment: a reminder created anyway would fire at once, and
         * the person who asked for "15 minutes before" would get it now.
         *
         * The same shape as [UNSUPPORTED_MESSAGE]: a plain message, read at the
         * point of refusal, for the same reason — the read of a compose
         * resource hops to another dispatcher, which takes the refusal off the
         * clock the slot tests settle on.
         *
         * The localized half of this fact lives where the user reads it: the
         * reminder sheet says that the date comes first, before the user can
         * pick an offset.
         */
        const val MISSING_DUE_DATE_MESSAGE = "A reminder needs a due date to count back from"

        /**
         * Shown when the chosen offset places the reminder's fire moment at or before the
         * current time.
         *
         * Both platform schedulers refuse to arm a past-due reminder — they raise
         * `ReminderNotArmedException` rather than return without arming — so persisting
         * one would store a row that can never notify. The refusal happens before any
         * write, and an edit of an existing reminder that lands in the past leaves the
         * previous row and its armed timer untouched.
         *
         * Plain string read at the point of refusal, for the same dispatcher/test-clock
         * reason as the messages above.
         */
        const val PAST_DUE_MESSAGE = "That reminder time is already in the past"
    }

    private val _state = MutableStateFlow(TaskRemindersState())
    override val state: StateFlow<TaskRemindersState> = _state.asStateFlow()

    init {
        scope.launch {
            scheduling.reminderRepo.watchByTask(taskId).collect { reminders ->
                _state.value = TaskRemindersState(reminders = reminders)
            }
        }
    }

    override fun onIntent(intent: TaskRemindersIntent) {
        when (intent) {
            is TaskDetailIntent.Domain.SetReminder -> setReminder(intent.offset)
            TaskDetailIntent.Domain.DeleteReminder -> clearReminder()
        }
    }

    private fun setReminder(offset: ReminderOffset) =
        scope.launch {
            scheduling.reminderMutationCoordinator.mutate {
                // The task is read **inside** the lock, and from the repository rather
                // than from the screen's state flow.
                //
                // A snapshot taken before the lock describes a moment that may be gone:
                // the calendar sync can move the task while this coroutine waits for the
                // lock, and a reminder computed from the stale snapshot would count back
                // from a due moment the task no longer has. The lock makes the *owners*
                // serial; it does not refresh a value that was read before it was taken.
                val task = core.taskRepo.get(taskId)
                if (offset == ReminderOffset.AT_DUE) {
                    clearReminders(taskId)
                    return@mutate
                }
                // The task is gone: there is nothing to remind about, and a reminder
                // without a task is a row nobody can explain.
                if (task == null) return@mutate
                // Checked before the write, not after: the row is the half the user can see, and a
                // stored row renders as a live reminder forever while the alarm stays unarmed.
                //
                // The delivery half is checked first, because the scheduler's capability is the
                // *conjunction* of the two: a host whose notifications are off reports an
                // unsupported scheduler too, and such a user would be told that their desktop
                // cannot schedule reminders when the real cause is a notification permission
                // they can grant. The alarm would fire into nothing, and the stored row would
                // still render as a live reminder — the same lie as an unarmed alarm, one step
                // later. The permission can be revoked while the app runs, so the answer is
                // read per write.
                if (!scheduling.notifier.isSupported) {
                    onError(NOTIFICATIONS_OFF_MESSAGE)
                    return@mutate
                }
                // The scheduling half, read after the delivery one, so that the message names
                // the cause the user can act on.
                if (!scheduling.reminderScheduler.isSupported) {
                    onError(UNSUPPORTED_MESSAGE)
                    return@mutate
                }
                // The third gate: a relative reminder counts back from the due
                // moment, and a task without a date has no such moment. Created
                // anyway, it would fire at once — "15 minutes before" would arrive
                // now, and the row would show a live reminder for a moment the
                // person never chose.
                val dueDate = task.dueDate
                if (dueDate == null) {
                    onError(MISSING_DUE_DATE_MESSAGE)
                    return@mutate
                }
                val userId = core.taskRepo.currentUserId()
                val fireAt =
                    dueInstant(
                        dueDate,
                        task.dueTime,
                        offset,
                        scheduling.timeZoneProvider.current(),
                    )
                // Before any read or write: a stored row whose fire moment has already passed
                // is never armed by either platform scheduler, so persisting it would render a
                // live reminder that cannot notify. Refuse without touching the previous row or
                // its timer; `<=` also rejects fireAt == now.
                if (fireAt <= context.clock.now().toEpochMilliseconds()) {
                    onError(PAST_DUE_MESSAGE)
                    return@mutate
                }
                // Read the previous row under the same lock that performs the mutation.
                // StateFlow can lag behind repository writes and must not drive compensation.
                val previousReminder =
                    scheduling.reminderRepo
                        .watchByTask(taskId)
                        .first()
                        .firstOrNull()
                val reminder =
                    Reminder(
                        id = previousReminder?.id ?: ReminderId.generate(),
                        taskId = task.id,
                        userId = userId,
                        type = ReminderType.Gentle,
                        offsetMinutes = -offset.minutes,
                        fireAt = fireAt,
                        recurringPattern = null,
                        viewId = sourceViewId,
                    )
                val upserted = scheduling.reminderRepo.upsert(reminder)
                if (upserted.isFailure) {
                    onError("Failed to set reminder")
                    return@mutate
                }

                try {
                    scheduling.reminderScheduler.schedule(reminder)
                } catch (ce: CancellationException) {
                    val compensationError = compensateScheduleCancellation(previousReminder, reminder, userId)
                    if (compensationError != null) ce.addSuppressed(compensationError)
                    throw ce
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    // The broad Exception boundary is intentional here: a schedule failure must
                    // always run compensation. The suppression targets the catch parameter (the
                    // element detekt flags); annotating the `when` inside the block does not cover it.
                    when (val compensation = compensateScheduleFailure(previousReminder, reminder, userId, e)) {
                        is CompensationResult.Restored -> onError(platformRefusalMessage() ?: "Failed to set reminder")
                        is CompensationResult.CompensationFailed -> onError(compensation.message)
                    }
                }
            }
        }

    private sealed interface CompensationResult {
        data object Restored : CompensationResult

        data class CompensationFailed(val message: String) : CompensationResult
    }

    /**
     * The message that names why the platform refused the alarm, or null when the refusal
     * has no cause the platform can name.
     *
     * The capability is read again here, because the refusal may *be* the capability: a
     * Desktop whose user manager went away between the gate and the arm refuses the alarm
     * for exactly that reason, and "failed to set reminder" would hide it from the user —
     * the honest answer names the environment, the way the gate above does.
     *
     * The delivery half is read first for the same reason it is read first in the gate: the
     * scheduler's capability is the conjunction of the two halves.
     */
    private fun platformRefusalMessage(): String? =
        when {
            !scheduling.notifier.isSupported -> NOTIFICATIONS_OFF_MESSAGE
            !scheduling.reminderScheduler.isSupported -> UNSUPPORTED_MESSAGE
            else -> null
        }

    private suspend fun compensateScheduleCancellation(
        previousReminder: Reminder?,
        reminder: Reminder,
        userId: UserId,
    ): Throwable? =
        withContext(NonCancellable) {
            if (previousReminder == null) {
                val deleteError =
                    captureResultError { scheduling.reminderRepo.delete(reminder.id, reminder.userId) }
                val cancelError =
                    captureCompensationError {
                        scheduling.reminderScheduler.cancel(reminder.id, userId)
                    }
                return@withContext combineCompensationErrors(primary = deleteError, secondary = cancelError)
            }

            val restoreError = captureResultError { scheduling.reminderRepo.upsert(previousReminder) }
            if (restoreError != null) {
                val cancelError =
                    captureCompensationError {
                        scheduling.reminderScheduler.cancel(reminder.id, userId)
                    }
                return@withContext combineCompensationErrors(primary = restoreError, secondary = cancelError)
            }
            captureCompensationError {
                scheduling.reminderScheduler.schedule(previousReminder)
            }
        }

    private suspend fun compensateScheduleFailure(
        previousReminder: Reminder?,
        reminder: Reminder,
        userId: UserId,
        original: Exception,
    ): CompensationResult =
        withContext(NonCancellable) {
            if (previousReminder == null) {
                val deleteError =
                    captureResultError { scheduling.reminderRepo.delete(reminder.id, reminder.userId) }
                val cancelError =
                    captureCompensationError {
                        scheduling.reminderScheduler.cancel(reminder.id, userId)
                    }
                val compensationError = combineCompensationErrors(primary = deleteError, secondary = cancelError)
                return@withContext compensationResult(
                    compensationError = compensationError,
                    original = original,
                    failureMessage = "Failed to set reminder and failed to roll back saved reminder",
                )
            }

            val restoreError = captureResultError { scheduling.reminderRepo.upsert(previousReminder) }
            if (restoreError != null) {
                val cancelError =
                    captureCompensationError {
                        scheduling.reminderScheduler.cancel(reminder.id, userId)
                    }
                val compensationError = combineCompensationErrors(primary = restoreError, secondary = cancelError)
                return@withContext compensationResult(
                    compensationError = compensationError,
                    original = original,
                    failureMessage = "Failed to set reminder and failed to restore previous reminder",
                )
            }

            val rearmError =
                captureCompensationError {
                    scheduling.reminderScheduler.schedule(previousReminder)
                }
            compensationResult(
                compensationError = rearmError,
                original = original,
                failureMessage = "Failed to set reminder and failed to restore previous reminder",
            )
        }

    private fun compensationResult(
        compensationError: Throwable?,
        original: Exception,
        failureMessage: String,
    ): CompensationResult {
        if (compensationError == null) return CompensationResult.Restored
        // The original schedule failure was an ordinary error, so this coroutine is not being
        // genuinely cancelled. A CancellationException captured during compensation is a
        // compensation-internal failure (an injected/spurious CE). Promoting it to the thrown
        // outcome would masquerade as job cancellation, skip the user-facing error below and
        // demote the original failure to a suppressed extra. Instead keep the original error
        // primary, attach the compensation error (CE included) as suppressed, and report the
        // normal compensation failure. Genuine cancellation of the original schedule call
        // takes the `catch (ce: CancellationException)` path and rethrows that original CE via
        // compensateScheduleCancellation; it never reaches this normal-failure helper.
        original.addSuppressedDistinct(compensationError)
        return CompensationResult.CompensationFailed(failureMessage)
    }

    private fun combineCompensationErrors(
        primary: Throwable?,
        secondary: Throwable?,
    ): Throwable? =
        when {
            primary == null -> secondary
            secondary == null -> primary
            primary is CancellationException -> primary.also { it.addSuppressedDistinct(secondary) }
            secondary is CancellationException -> secondary.also { it.addSuppressedDistinct(primary) }
            else -> primary.also { it.addSuppressedDistinct(secondary) }
        }

    private fun Throwable.addSuppressedDistinct(other: Throwable) {
        if (this === other || suppressedExceptions.any { it === other }) return
        addSuppressed(other)
    }

    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation")
    private suspend fun captureCompensationError(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (ce: CancellationException) {
            // Compensation runs in NonCancellable; preserve cancellation as a throwable
            // so the original cancellation can still be rethrown with this suppressed.
            ce
        } catch (e: Exception) {
            e
        }

    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation")
    private suspend fun captureResultError(block: suspend () -> Result<Unit>): Throwable? =
        try {
            block().exceptionOrNull()
        } catch (ce: CancellationException) {
            ce
        } catch (e: Exception) {
            e
        }

    private fun clearReminder() =
        scope.launch {
            scheduling.reminderMutationCoordinator.mutate {
                clearReminders(taskId)
            }
        }

    /**
     * Removes the reminder: the alarm first, then the row.
     *
     * The row is deleted even when the cancellation could not be confirmed. That is not a
     * silent loss: the row is the half that keeps a stale alarm harmless — a unit that
     * fires afterwards finds no row and shows nothing — and refusing to delete it would
     * leave a reminder the user asked to remove, armed and able to deliver again. The
     * scheduler logs the unconfirmed cancellation; the user sees a removed reminder, which
     * is the truth about the reminder itself.
     */
    private suspend fun clearReminders(taskId: TaskId) {
        val userId = core.taskRepo.currentUserId()
        scheduling.reminderScheduler.cancelByTask(taskId, userId)
        scheduling.reminderRepo
            .deleteByTask(taskId)
            .onFailure { onError("Failed to remove reminder") }
    }
}
