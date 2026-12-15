package com.singularity.todo.feature.reminders

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId

/**
 * Platform-aware scheduler port for [Reminder] alarms.
 *
 * Android implementation: [AlarmManagerReminderScheduler][com.singularity.todo.feature.reminders.AlarmManagerReminderScheduler]
 * JVM implementation: [JvmReminderScheduler][com.singularity.todo.feature.reminders.JvmReminderScheduler]
 *
 * ## Multi-profile keys
 * All alarm keys are scoped to `userId` to prevent cross-profile collisions:
 * `"reminder:${userId.value}:${reminderId.value}"`
 *
 * ## Platform support
 * See [isSupported]. A platform whose implementation is a no-op must report `false`,
 * so that no caller persists a reminder that will never fire.
 */
interface ReminderScheduler {
    /**
     * Whether this platform can actually arm an alarm for a [Reminder].
     *
     * ## Why this is a member of the port and not a UI-layer constant
     *
     * A reminder is a two-part claim: the row in the database *and* the alarm in the
     * OS. Both have to happen for the reminder to mean anything, and a caller that
     * writes the row on a platform that cannot arm the alarm has produced a reminder
     * that never fires while the UI says it was set. `JvmReminderScheduler` is a no-op
     * on all three methods, so on desktop every reminder was accepted and silently
     * discarded at fire time.
     *
     * Reading the flag here means the *implementation* is the authority — the same
     * way `CalendarPermissionRequester.isSupported` answers per platform without
     * making a call that can fail, rather than a hardcoded `platform == "Android"`
     * check in common code. A capability that has to be duplicated per call site is
     * one that will drift.
     *
     * Callers must consult this before persisting a reminder, not only before
     * scheduling: the row is the part that lies to the user, because the alarm is
     * invisible and a stored row renders as a working reminder forever.
     */
    val isSupported: Boolean

    /**
     * Schedules a one-shot or recurring [reminder] to fire at [Reminder.fireAt].
     * Recurring reminders are rescheduled by callers after each fire.
     *
     * ## Contract on an unsupported platform
     *
     * Implementations that cannot arm an alarm **must throw**
     * [RemindersUnsupportedException], not return normally. A silent success here is the
     * defect this contract exists to prevent: the caller proceeds to believe a reminder
     * was armed, and the user gets a reminder that never fires with no indication that
     * anything is wrong.
     *
     * Callers are still expected to check [isSupported] *before persisting the row*,
     * because the row is the half that misleads — by the time this method is reached,
     * the reminder is already stored. The exception is the backstop that turns a missed
     * check into a visible failure rather than a silent one; it is not a substitute for
     * the check.
     */
    suspend fun schedule(reminder: Reminder)

    /**
     * Cancels a scheduled alarm for [id] belonging to [userId].
     * No-op if no alarm is currently scheduled.
     *
     * Must stay a **no-op** on an unsupported platform, unlike [schedule]. Nothing was
     * ever armed, so "cancelled" is already the true state; throwing would make cleanup
     * paths (deleting a task, dropping a due date) fail for no reason, and would leave
     * the user unable to tidy up rows written by an older build.
     */
    suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    )

    /**
     * Cancels all scheduled alarms for every reminder attached to [taskId].
     * Used when a task is deleted or has its due date removed.
     *
     * No-op on an unsupported platform, for the same reason as [cancel].
     */
    suspend fun cancelByTask(
        taskId: TaskId,
        userId: UserId,
    )
}

/**
 * Thrown when [ReminderScheduler.schedule] deliberately does **not** arm a reminder even
 * though the host is supported and the call was reached.
 *
 * The one case today is a reminder whose fire moment has already passed by the time the
 * scheduler arms it. The slot's own pre-write past-due check is only fast user validation:
 * time can pass between that check and the arm (a slow database write, a clock jump, a
 * reschedule raced against the clock), so the scheduler re-checks at arm time. Returning
 * normally there would be a silent success — the caller would believe a live alarm exists
 * for a row that can never notify, leaving a false-active reminder. Throwing turns that
 * raced arm into an explicit failure the slot rolls back: a new reminder's row is deleted
 * and its alarm cancelled; an edit restores the previous row and re-arms its timer.
 *
 * ## Why a distinct type
 *
 * It is an [IllegalStateException], so the existing broad schedule boundaries
 * (`catch (e: Exception)` in the slot, `runCatchingResult` in sync) keep catching it and the
 * interface signature does not change. The dedicated type additionally lets a caller that
 * *expects* a raced past-due refusal — the boot/data-changed re-arm loop, which already
 * filtered future rows and only loses the race to elapsed time — narrow-catch just this
 * refusal and skip that one item without swallowing manager/IO failures.
 *
 * It is distinct from [RemindersUnsupportedException]: the platform can arm alarms; this
 * specific reminder was not armed because its time is already past, not because the host
 * lacks a scheduler.
 */
class ReminderNotArmedException(message: String) : IllegalStateException(message)
