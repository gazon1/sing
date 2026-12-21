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
     * that never fires while the UI says it was set. That is why the Desktop backend
     * exists at all: `JvmReminderScheduler` arms one systemd user timer per reminder,
     * and a host without a user manager — or without a way to deliver a notification —
     * reports `false` rather than accepting rows it cannot honour.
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
     *
     * ## What the returned outcome is for
     *
     * The alarm and the reminder row are two different pieces of state, owned by two
     * different systems: the OS scheduler and the database. A cancellation can succeed at
     * the first and fail at the second, and — much worse — it can *neither* be confirmed
     * nor denied, because the platform that owns the alarm stopped answering. Returning
     * [ReminderCancelOutcome.Cancelled] in that case would be a claim the platform cannot
     * back: "the alarm is gone" when all that is known is "nobody answered".
     *
     * So the port reports what it achieved: [ReminderCancelOutcome.Unconfirmed] when the
     * platform could not be asked or refused to stop the alarm.
     *
     * ## Why this is a return value and not an exception
     *
     * A cancellation runs on cleanup paths — deleting a task, dropping a due date,
     * rolling back a failed schedule. An exception there makes the cleanup fail, and a
     * cleanup that always fails makes the operation it cleans up after impossible: the
     * user could never delete a task whose alarm the platform stopped tracking. The
     * caller decides what an unconfirmed cancellation means for it; the port only
     * refuses to lie about it.
     */
    suspend fun cancel(
        id: ReminderId,
        userId: UserId,
    ): ReminderCancelOutcome

    /**
     * Cancels all scheduled alarms for every reminder attached to [taskId].
     * Used when a task is deleted or has its due date removed.
     *
     * No-op on an unsupported platform, for the same reason as [cancel].
     *
     * Returns [ReminderCancelOutcome.Unconfirmed] if **any** of the alarms could not be
     * confirmed cancelled — the aggregate is deliberately pessimistic, because a caller
     * that learns about one unconfirmed alarm learns about all of them.
     */
    suspend fun cancelByTask(
        taskId: TaskId,
        userId: UserId,
    ): ReminderCancelOutcome
}

/**
 * What a cancellation achieved on the platform that owns the alarm.
 *
 * ## Why this is a type and not a boolean
 *
 * A boolean cannot say "the alarm was never there" apart from "the alarm was stopped",
 * and neither of those is the same as "the platform would not answer". The three are
 * different facts with different consequences, and the difference is the whole point of
 * the type: a caller that deletes a reminder row needs to know that the row it is
 * deleting is what stops a stale alarm from delivering anything, and a caller that
 * re-arms a timer needs to know that the old one is really gone before it creates a
 * second one.
 */
sealed interface ReminderCancelOutcome {
    /**
     * The alarm is confirmed gone: it was stopped, or there was nothing to stop.
     *
     * The idempotent success. "There was no such unit" and "the unit was stopped" are
     * the same state — not armed — and both are a successful cancellation.
     */
    data object Cancelled : ReminderCancelOutcome

    /**
     * The platform could not confirm that the alarm is gone.
     *
     * [reason] says what was observed, in the platform's own terms, so the fact is
     * diagnosable from a log line and not only from the fact that something failed.
     *
     * The alarm may or may not still be armed. A caller that deletes the reminder row
     * removes the *other* half of the reminder, and a stale alarm that fires afterwards
     * finds no row and shows nothing — so deleting the row is safe, and is often the
     * right thing to do. A caller that re-arms a timer is not: it would create a second
     * alarm for the same reminder.
     */
    data class Unconfirmed(val reason: String) : ReminderCancelOutcome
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
