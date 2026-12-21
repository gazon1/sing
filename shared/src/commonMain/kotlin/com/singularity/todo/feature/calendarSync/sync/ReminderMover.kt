package com.singularity.todo.feature.calendarSync.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.reminders.ReminderCancelOutcome
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.util.dueInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone

/**
 * Moves a task's one-shot reminders to follow its new due time.
 *
 * ## Why this is a class of its own
 *
 * A move is three acts on two halves of one reminder — cancel the old alarm, arm the
 * replacement, write the row — and each of them can fail in a way that has to be undone.
 * The compensation for those failures is as much code as the move itself, and it is
 * about the *pair* (row and alarm), not about the calendar sync that started it.
 *
 * ## One lock, one reminder, one snapshot
 *
 * The caller holds `ReminderMutationCoordinator` across the task write and this move,
 * and the rows are read under it. The task detail screen changes the same rows, and it
 * used to hold a lock of its own — so the two could interleave: the sync read the old
 * row, the user changed the reminder, and the sync went on to write its own row and arm
 * its own alarm over the user's change. The user's choice was gone, and the row and the
 * alarm could describe different moments. With one lock, a reminder is changed by one
 * owner at a time, and the move is computed from the row as it is when the lock is taken.
 *
 * ## What a move is allowed to leave behind
 *
 * A move is not one write, it is three acts on two halves of one reminder: the row in the
 * database and the alarm in the OS. The two have to agree. A row that says a time no
 * alarm will fire is a reminder that never arrives; a live alarm over a row that says
 * something else delivers the reminder at the wrong moment — earlier than the user asked
 * for, because the delivery reads the row by id and never checks its `fireAt` against
 * the alarm that fired.
 *
 * So the move is done in the only order that cannot leave the two apart:
 *
 * 1. **Cancel the old alarm, and require the confirmation.** While the old alarm may
 *    still be armed, a replacement for the same reminder cannot be armed safely, and the
 *    row must keep the old time — the old alarm may still fire, and it fires at the old
 *    time.
 * 2. **Arm the replacement.** If the arm is refused — a past-due time, a manager that
 *    would not arm it — nothing is written: the row keeps the old time and the previous
 *    alarm is put back, so the reminder still exists as the user left it.
 * 3. **Write the new time.** The row is written last, once the alarm exists, so the
 *    database never holds a time that no alarm will fire. If the write fails, the new
 *    alarm is dropped and the previous one restored.
 *
 * A reminder that only got its row rewritten is **not** moved: the notification would
 * still fire at the old time, and counting it would tell the sync engine that the
 * reminders follow the task when they do not.
 *
 * ## A move that lands in the past
 *
 * Both schedulers refuse to arm a past-due alarm — a moment that has passed cannot
 * produce a notification. So a move that lands in the past is not a move: the arm is
 * refused, the row keeps the time it had, and the previous alarm is put back. The
 * reminder the user set up therefore survives the move instead of being rewritten to a
 * time that can never fire, and what happens to a reminder whose moment has passed is
 * the next re-arm's decision, not this class's.
 */
class ReminderMover(
    private val reminderRepository: ReminderRepository,
    private val reminderScheduler: ReminderScheduler,
    private val userId: UserId,
    private val timeZone: () -> TimeZone,
    private val logger: Logger = Logger.withTag("ReminderMover"),
) {
    /**
     * Moves the reminders of the task that moved, and reports how many moved.
     *
     * The caller holds the shared reminder lock, and holds it across the task write
     * too: the task write is what makes the new due moment known, and a reminder
     * written after that point already accounts for the new moment. Moving such a row
     * by the same delta would land it a delta too far.
     *
     * The offset is preserved rather than recomputed: the user chose "10 minutes
     * before", and a task that moved from Tuesday to Thursday should still be "10 minutes
     * before".
     *
     * Recurring reminders are left alone. Their `fireAt` is the next occurrence of a
     * pattern the app recomputes, not a single point in time, and rewriting it from a
     * new due date would corrupt the series rather than move it.
     */
    suspend fun move(
        before: Task,
        after: Task,
    ): Int {
        val oldMoment = dueMoment(before) ?: return 0
        val newMoment = dueMoment(after) ?: return 0
        if (oldMoment == newMoment) return 0
        val deltaMs = newMoment - oldMoment
        val taskId = before.id
        // The rows are read under the lock the caller took, so they are the rows as
        // they are when the move starts — not a snapshot the user may have changed
        // since.
        var moved = 0
        reminderRepository
            .watchByTask(taskId)
            .first()
            .filter { it.recurringPattern == null }
            .forEach { reminder ->
                if (moveReminder(reminder, deltaMs)) moved++
            }
        return moved
    }

    /**
     * The due moment a task's reminders are counted back from.
     *
     * The same convention the task detail screen uses when it computes a fire moment
     * (`dueInstant`): a task without a due *time* is due at noon, not at midnight. A
     * different convention here would make every reminder of a task without a due time
     * move by the wrong delta.
     */
    private fun dueMoment(task: Task): Long? {
        val dueDate = task.dueDate ?: return null
        return dueInstant(dueDate, task.dueTime, ReminderOffset.AT_DUE, timeZone())
    }

    /**
     * Moves one reminder, and reports whether it moved.
     *
     * The order and the compensation are described on the class; this is that
     * description as code. Every failure ends with the reminder in a state the user can
     * still understand: the row keeps the time it had, and the alarm that belongs to it
     * is either the one that was already there or the one that is put back.
     *
     * The suppression is deliberate: the repair has to run *before* the cancellation is
     * rethrown — the coroutine that would have run the ordinary compensation is gone —
     * and the rule asks for the rethrow to be the first statement of the catch. The
     * cancellation is rethrown at the end of it, and a repair that failed is attached to
     * it as a suppressed error.
     */
    @Suppress("NoSwallowedCancellation")
    private suspend fun moveReminder(
        reminder: Reminder,
        deltaMs: Long,
    ): Boolean {
        // The offset is carried over rather than recomputed: the row says how long
        // before the due moment the user wanted to be reminded, and the move shifts the
        // fire moment by the task's delta without touching that choice.
        val shifted = reminder.copy(fireAt = reminder.fireAt + deltaMs)
        return try {
            moveLocked(reminder, shifted)
        } catch (ce: CancellationException) {
            // The sync was cancelled between the confirmation of the old alarm's stop
            // and the write of the new row. The row and the alarm may now disagree, and
            // the ordinary compensation does not run for a cancellation: the coroutine
            // is gone, and the next suspension point would throw before it repaired
            // anything. So the repair is made here, in a context that cannot be
            // cancelled, and the cancellation is rethrown afterwards — it is the reason
            // the import stopped, and a repair that failed is a fact about the repair,
            // not a replacement for the reason.
            val repairError =
                withContext(NonCancellable) {
                    reconcileAfterCancellation(reminder, shifted)
                }
            if (repairError != null) ce.addSuppressed(repairError)
            throw ce
        }
    }

    /**
     * The three acts of the move, in order, with the compensation for each of them.
     */
    private suspend fun moveLocked(
        reminder: Reminder,
        shifted: Reminder,
    ): Boolean {
        // 1. The old alarm has to be gone before a replacement can be armed, and its
        //    disappearance has to be confirmed. An unconfirmed cancellation means the old
        //    alarm may still be live: arming a replacement over it would leave two alarms
        //    for one reminder, and writing the new time would make the old alarm deliver
        //    the reminder before the time the user chose.
        val cancelled = runCatchingResult { reminderScheduler.cancel(reminder.id, userId) }
        val outcome = cancelled.getOrNull()
        if (outcome !is ReminderCancelOutcome.Cancelled) {
            // Two ways to get here: the cancellation itself failed, or it answered that
            // it could not confirm the alarm is gone. Both mean the same thing for the
            // move — the old alarm may still be live — and both say why in the log.
            val detail =
                (outcome as? ReminderCancelOutcome.Unconfirmed)?.reason
                    ?: cancelled.exceptionOrNull()?.message
                    ?: "the cancellation failed"
            logger.w(cancelled.exceptionOrNull()) {
                "The previous alarm of reminder ${reminder.id.value} could not be confirmed " +
                    "stopped ($detail); its time was left where it was"
            }
            return false
        }

        // 2. The replacement alarm, before the row. A row that says a time no alarm will
        //    fire is a reminder that never arrives, and the write is the cheap, reversible
        //    half — the arm is not.
        val armed = runCatchingResult { reminderScheduler.schedule(shifted) }
        if (armed.isFailure) {
            // The old alarm is gone and the new one was refused — a past-due time, or a
            // manager that would not arm it. The row still says the old time, so the old
            // alarm is the one that belongs to it: put it back.
            restoreAlarmFor(reminder)
            logger.w(armed.exceptionOrNull()) {
                "Could not arm the new alarm of reminder ${reminder.id.value}; " +
                    "its time was left where it was"
            }
            return false
        }

        // 3. The row, last. `upsert` returns a `Result` of its own, so a successful call
        //    can still be a business failure — a constraint, a write the database
        //    refused. That is not an exception, so both outcomes are inspected separately:
        //    a row that was not written is a row that still says the old time.
        val persisted = runCatchingResult { reminderRepository.upsert(shifted) }
        val saved = persisted.getOrNull()?.isSuccess == true
        if (!saved) {
            // The alarm is armed but the row was not written. Drop the new alarm and put
            // the previous one back: the row never held the new time, so the previous
            // alarm is the one that belongs to it.
            restoreAlarmFor(reminder)
            logger.w(persisted.exceptionOrNull() ?: persisted.getOrNull()?.exceptionOrNull()) {
                "Could not move reminder ${reminder.id.value} with task ${reminder.taskId.value}"
            }
            return false
        }
        return true
    }

    /**
     * Puts the alarm that belongs to [row] back.
     *
     * The stop is confirmed first. Arming over an alarm the platform could not confirm
     * stopped would leave two alarms for one reminder, and the one that fires first
     * delivers the reminder at a moment the row does not name — the failure this whole
     * path exists to prevent. So an unconfirmed stop means no alarm is armed, and the
     * fact is reported instead of being papered over with a second alarm.
     *
     * Best effort, and deliberately not fatal: the moment may be in the past by now —
     * the task moved earlier — and both schedulers refuse a past-due arm. The failure is
     * logged rather than raised, because a row whose alarm is missing is recoverable by
     * the next re-arm, while an exception here would abandon the rest of the import and
     * the task edits already applied.
     */
    private suspend fun restoreAlarmFor(row: Reminder): Throwable? {
        val cancelled = runCatchingResult { reminderScheduler.cancel(row.id, userId) }
        val outcome = cancelled.getOrNull()
        if (cancelled.isFailure) {
            logger.w(cancelled.exceptionOrNull()) {
                "Could not confirm that the alarm of reminder ${row.id.value} was stopped"
            }
            return cancelled.exceptionOrNull()
        }
        if (outcome !is ReminderCancelOutcome.Cancelled) {
            logger.w {
                "The alarm of reminder ${row.id.value} could not be confirmed stopped; " +
                    "no alarm was armed over it"
            }
            return IllegalStateException(
                "the alarm of reminder ${row.id.value} could not be confirmed stopped",
            )
        }
        return runCatchingResult { reminderScheduler.schedule(row) }
            .onFailure { error ->
                logger.w(error) {
                    "Could not restore the previous alarm of reminder ${row.id.value}"
                }
            }.exceptionOrNull()
    }

    /**
     * Puts the reminder back together after a cancellation interrupted the move.
     *
     * The row is the truth: it is read again, because a write that was cancelled may or
     * may not have committed — a cancelled write is not a write that did not happen. What
     * the row says decides which alarm has to exist:
     *
     * - the new row is there → the alarm for the new moment is the one that belongs to
     *   it, so it is armed;
     * - the old row is there → the old alarm is the one that belongs to it, so the alarm
     *   that may be armed (the new one) is stopped first, and only a *confirmed* stop
     *   allows the old one to be armed;
     * - no row → nobody's reminder any more, so no alarm may deliver it.
     *
     * Returns the failure, if there was one, so the caller can attach it to the
     * cancellation that caused the repair — the cancellation stays the reason the import
     * stopped.
     *
     * The suppression is deliberate: the repair's own failure — including a cancellation
     * inside it — is captured and returned as a value, so that it can be attached to the
     * cancellation that caused the repair. Rethrowing it here would replace the reason
     * the import stopped with a fact about the repair.
     */
    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation")
    private suspend fun reconcileAfterCancellation(
        reminder: Reminder,
        shifted: Reminder,
    ): Throwable? =
        try {
            val current = reminderRepository.get(reminder.id, userId)
            when {
                current == null -> {
                    // The row is gone: a reminder nobody owns any more must not be
                    // delivered, so the alarm is stopped and nothing is armed.
                    val cancelled = runCatchingResult { reminderScheduler.cancel(reminder.id, userId) }
                    val outcome = cancelled.getOrNull()
                    when {
                        cancelled.isFailure -> {
                            cancelled.exceptionOrNull()
                        }

                        outcome !is ReminderCancelOutcome.Cancelled -> {
                            IllegalStateException(
                                "the alarm of the deleted reminder ${reminder.id.value} " +
                                    "could not be confirmed stopped",
                            )
                        }

                        else -> {
                            null
                        }
                    }
                }

                current.fireAt == shifted.fireAt -> {
                    // The new row was committed before the cancellation: the alarm that
                    // matches it is the one that has to exist. Arming it again replaces
                    // whatever is armed under the same key.
                    runCatchingResult { reminderScheduler.schedule(current) }
                        .onFailure { error ->
                            logger.w(error) {
                                "Could not arm the alarm of reminder ${current.id.value}"
                            }
                        }.exceptionOrNull()
                }

                else -> {
                    restoreAlarmFor(current)
                }
            }
        } catch (e: Exception) {
            e
        }
}
