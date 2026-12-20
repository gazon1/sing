package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.feature.alarms.AlarmContract
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.CancellationException

/**
 * Delivers one reminder: read it, show it, retire it if it was a one-shot.
 *
 * ## Why this exists, and what it replaced
 *
 * These four steps — look up the row, read the fresh task title, compute the text with
 * [ReminderFireLogic], post, then delete if `shouldDelete` — were written **three times**:
 *
 * - `AlarmReceiver.handleReminderFire` (Android, single fire)
 * - `AlarmReceiver.rescheduleAll`'s catch-up loop (Android, boot catch-up)
 * - the Desktop `fire-reminder` launcher, via [ReminderDelivery] itself
 *
 * Three copies is past the point where "keep them the same" survives contact with a
 * codebase. Every one of them is correct today; the question is which one is correct in
 * six months, and the answer was going to be "whichever nobody touched". The steps that
 * could drift are exactly the ones that matter and are easiest to get subtly wrong:
 * whether the tag is scoped by the firing user or the row's owner, whether a delete
 * failure changes the outcome, and whether a missing task still produces a notification.
 *
 * ## What this does not own
 *
 * It does not own *when* a reminder fires, or the process lifecycle around it. Android
 * still drives it from a `BroadcastReceiver` with `goAsync()`; Desktop still drives it
 * from a one-shot process. Those are genuinely different and belong to their platforms.
 * What is not different is what happens to the row once the platform has decided to fire
 * it, and that is now written once.
 *
 * ## Ordering is load-bearing
 *
 * The row is read through the **owner-scoped** [ReminderRepository.get], and the task title
 * through [TaskRepository.get], which **is** scoped to the active profile. A caller that
 * fires before the profile is resolved reads no title and posts a nameless notification —
 * a silent degradation with a misleading message. Both platforms resolve the profile first
 * for this reason.
 *
 * ## The delivery is one critical section
 *
 * The row is read, checked, shown and retired **under the reminder lock**, and the check is
 * against the fire moment the *alarm* was armed for — not against whatever the row says
 * now. A reminder the user moved after the alarm was armed would otherwise be delivered at
 * the old moment: the alarm carries the old time, the row carries the new one, and the
 * delivery — which reads the row by id — cannot tell that the two disagree. The alarm's own
 * fire moment is what says which row the alarm was armed for, so it travels with the alarm:
 * in the `PendingIntent` on Android, in the unit's argv on Desktop, and in the enumerated
 * snapshot in the catch-up.
 *
 * A row that has changed is not shown and not retired — the notification would be for a
 * moment the user has moved away from, and the deletion would retire the reminder they
 * just set. That is [Outcome.Superseded], and it is not an error: nothing failed, and there
 * is nothing to retry.
 *
 * ## The lock, and what it does not do
 *
 * The critical section above is held under [ReminderMutationCoordinator], which takes two
 * locks: the in-process mutex, and — on a host with more than one process — a
 * [CrossProcessReminderLock].
 *
 * The in-process mutex is enough on Android, where the app owns the reminders and fires
 * them itself. It is **not** enough on the Desktop, where the one-shot delivery runs in
 * the `fire-reminder` process that systemd starts: that process has its own mutex, and
 * two mutexes do not serialize anything. Without the cross-process lock the delivery
 * could read the row, let the app move the reminder, and show the notification for the
 * old moment — and the re-read before the retirement would not help, because the
 * notification is already on the screen by then.
 *
 * So the guarantee is: the row cannot change between the check and the show, on any host
 * that has more than one process touching reminders. The re-read before the retirement is
 * a second line of defence, not the guarantee: it protects the *row* (a row that changed
 * is not deleted), while the lock protects the *notification*.
 */
class ReminderDelivery(
    private val reminderRepo: ReminderRepository,
    private val taskRepo: TaskRepository,
    private val notifier: Notifier,
    /**
     * The lock every reminder change takes, so a delivery cannot retire a row that
     * another owner is changing right now — and, on a host with more than one process,
     * so the row cannot change between the check and the show either.
     *
     * The delivery is the one owner that acts on a row it did not write: it reads the
     * reminder that fired, shows it, and then deletes it because a one-shot has been
     * shown. The row it deletes is keyed by id — and the task detail slot *edits* a
     * reminder under the same id. So without this lock the delivery could delete the row
     * the user has just changed: the user's new reminder would be gone, and the alarm
     * armed for it would find no row and show nothing.
     *
     * The lock is also what covers the notification itself: the Desktop delivers a
     * one-shot in another process, and that process's mutex is not the app's mutex. See
     * the class KDoc.
     */
    private val reminderMutationCoordinator: ReminderMutationCoordinator,
    private val logger: Logger = Logger.withTag("ReminderDelivery"),
) {
    /** What happened when a reminder was fired. */
    enum class Outcome {
        /** The notification was handed to the notifier. */
        Posted,

        /**
         * No such reminder for the active profile.
         *
         * Either it was deleted already, or it belongs to a profile that is not active.
         * The second case is why callers must resolve the profile before firing.
         */
        NotFound,

        /**
         * The host cannot display a notification.
         *
         * A distinct outcome rather than a silent [Posted], because a reminder that was
         * armed and then could not be shown is the one case where the user is worse off
         * than if it had never been created — and it is diagnosable only from a log.
         */
        NoNotifier,

        /**
         * The alarm that fired is not the reminder that is stored now.
         *
         * The row was moved after the alarm was armed — by the user, or by a calendar sync —
         * so the fire belongs to a moment the reminder no longer names. Nothing was shown
         * and nothing was deleted: the row that is stored now belongs to whoever changed
         * it.
         *
         * Not an error and not a failure to deliver: the notification was not owed, because
         * the alarm it would have carried was already replaced. The new alarm fires at the
         * new moment.
         */
        Superseded,
    }

    /**
     * Fire the reminder identified by [reminderId] on behalf of [userId].
     *
     * [userId] is the profile the fire is *charged to*, and it is what the delete is
     * scoped by — matching the alarm key, so a fire cannot retire another profile's row
     * even if the lookup were to return one.
     *
     * [expectedFireAt] is the fire moment the alarm that woke this delivery was armed for.
     * It is the only thing that distinguishes *this* fire from a fire of the same reminder
     * at another moment: the row is keyed by id, and the id does not change when the user
     * moves the reminder. A row whose fire moment no longer matches is not shown and not
     * retired — see [Outcome.Superseded]. Null when the caller cannot say (an alarm armed
     * by an older version, before the moment travelled with it): the delivery then has no
     * expectation to check and shows the row as it is.
     *
     * A failure to delete is logged and does not change the outcome: the notification was
     * shown, which is what the user was promised. Leaving the row behind means the
     * reminder fires again, which is recoverable; withholding the notification is not.
     * The failure is logged whether it arrives as an exception or as a failed `Result` —
     * the repository answers with a `Result` of its own, and the two are the same answer
     * for the caller.
     */
    suspend fun fire(
        reminderId: ReminderId,
        userId: UserId,
        expectedFireAt: Long?,
    ): Outcome {
        if (!notifier.isSupported) {
            logger.w { "No notifier on this host; reminder ${reminderId.value} cannot be shown" }
            return Outcome.NoNotifier
        }

        // One critical section: the row is read, checked, shown and retired together, so
        // nobody can move the reminder between the check and the post.
        return reminderMutationCoordinator.mutate {
            val current = reminderRepo.get(reminderId, userId)
            if (current == null) {
                logger.w { "Reminder not found for profile ${userId.value}: ${reminderId.value}" }
                return@mutate Outcome.NotFound
            }
            if (expectedFireAt != null && current.fireAt != expectedFireAt) {
                logger.w {
                    "Reminder ${reminderId.value} fired for $expectedFireAt but the row now says " +
                        "${current.fireAt}; it was not shown and not retired"
                }
                return@mutate Outcome.Superseded
            }
            deliver(current, userId)
        }
    }

    /**
     * Fire a [Reminder] whose row the caller already has.
     *
     * For the Android boot catch-up, which enumerates rows rather than looking each one
     * up: re-reading each row through [ReminderRepository.get] would filter it by the
     * active profile and drop every reminder belonging to another profile from a batch
     * that was explicitly built to be profile-complete.
     *
     * The firing profile is [reminder]'s own [Reminder.userId], because the caller
     * enumerated by owner and has no other profile to charge it to.
     *
     * The snapshot is **not** trusted as the current state: it is the row as it was when
     * it was enumerated, and the row may have been moved since. The row is read again
     * under the lock, and the snapshot's fire moment is the expectation the fresh row is
     * checked against — the same rule the alarm-driven path follows, because the
     * catch-up fires exactly what the enumeration said was due.
     */
    suspend fun fireKnown(reminder: Reminder): Outcome {
        if (!notifier.isSupported) {
            logger.w { "No notifier on this host; reminder ${reminder.id.value} cannot be shown" }
            return Outcome.NoNotifier
        }

        return reminderMutationCoordinator.mutate {
            val current = reminderRepo.get(reminder.id, reminder.userId)
            if (current == null) {
                logger.w { "Reminder ${reminder.id.value} is gone; nothing to fire" }
                return@mutate Outcome.NotFound
            }
            if (current.fireAt != reminder.fireAt) {
                logger.w {
                    "Reminder ${reminder.id.value} was enumerated for ${reminder.fireAt} but the " +
                        "row now says ${current.fireAt}; it was not shown and not retired"
                }
                return@mutate Outcome.Superseded
            }
            deliver(current, reminder.userId)
        }
    }

    /**
     * Shows the reminder and, if it was a one-shot, retires it — but only the row that
     * actually fired.
     *
     * The row is deleted only if it still says what the fired reminder said: the same fire
     * moment and the same offset. A row that changed in between belongs to whoever changed
     * it — the user picked a new time in the task detail — and deleting it would retire a
     * reminder the user has not seen yet.
     *
     * The comparison is the second line of defence, not the lock: the lock
     * ([ReminderMutationCoordinator], cross-process included) is what stops the row from
     * changing between the check and the show. The comparison stops the *deletion* of a row
     * that is not the one that fired — which also covers the case where the row was
     * changed by something that does not take the lock at all.
     *
     * A failure to post does not delete the row: the reminder was not shown, and the row
     * is the only record that it is still owed.
     */
    private suspend fun deliver(
        reminder: Reminder,
        userId: UserId,
    ): Outcome {
        val posted = post(reminder, userId)
        if (!posted) {
            logger.w {
                "Failed to post reminder ${reminder.id.value}; one-shot reminder row was not deleted " +
                    "(desktop has no automatic retry for missed reminders)"
            }
            return Outcome.NoNotifier
        }

        if (ReminderFireLogic.shouldDeleteAfterFire(reminder)) {
            // The owner's own row, not the active profile's: a catch-up fire belongs to
            // the profile it was enumerated for, which is not necessarily the active one.
            val current = reminderRepo.get(reminder.id, userId)
            if (current == null) {
                logger.w { "Reminder ${reminder.id.value} was already gone; nothing to retire" }
            } else if (current.fireAt != reminder.fireAt || current.offsetMinutes != reminder.offsetMinutes) {
                logger.w {
                    "Reminder ${reminder.id.value} changed since it fired " +
                        "(${current.fireAt} != ${reminder.fireAt}); it was not retired"
                }
            } else {
                // The repository answers with a `Result` of its own: the outer one says the
                // call itself failed, the inner one says the deletion failed. Both are the
                // same answer for the caller — the row is still there — and both are
                // logged, because a row that stays behind is a reminder that fires again.
                //
                // `runCatchingCancellable`, not `runCatching`: the latter also swallows
                // CancellationException, which would let a cancelled delete report success.
                val call = runCatchingCancellable { reminderRepo.delete(reminder.id, userId) }
                val thrown = call.exceptionOrNull()
                if (thrown != null) {
                    logger.w(thrown) { "Failed to delete reminder ${reminder.id.value}: ${thrown.message}" }
                } else {
                    // A cancellation that arrives *inside* the repository's answer is still
                    // a cancellation: the coroutine is gone, and the delivery must not
                    // report a retirement it did not perform.
                    val inner = call.getOrNull()?.exceptionOrNull()
                    if (inner is CancellationException) throw inner
                    if (inner != null) {
                        logger.w(inner) { "Failed to delete reminder ${reminder.id.value}: ${inner.message}" }
                    }
                }
            }
        }
        return Outcome.Posted
    }

    /**
     * The shared half of both entry points.
     *
     * The title is read **now**, not remembered from arm time — that is the entire reason
     * [ReminderFireLogic] exists, and the reason the Desktop backend runs a launcher that
     * opens the database instead of printing a title baked into a systemd unit.
     */
    private suspend fun post(
        reminder: Reminder,
        userId: UserId,
    ): Boolean {
        val taskTitle = taskRepo.get(reminder.taskId)?.title
        val outcome = ReminderFireLogic.execute(reminder, taskTitle)
        return runCatchingCancellable {
            notifier.post(
                AlarmContract.tagFor(userId, reminder.id),
                outcome.title,
                outcome.body,
                reminder.viewId?.raw,
            )
        }.onFailure { error ->
            logger.w(error) { "Notifier failed for reminder ${reminder.id.value}" }
        }.isSuccess
    }
}
