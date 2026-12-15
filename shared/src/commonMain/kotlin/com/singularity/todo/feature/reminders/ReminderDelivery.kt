package com.singularity.todo.feature.reminders

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.notifications.Notifier
import com.singularity.todo.feature.alarms.AlarmContract
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository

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
 * [fire] reads the row through [ReminderRepository.get], which is **scoped to the active
 * profile**. A caller that fires before the profile is resolved gets `null` and reports
 * [Outcome.NotFound] for a reminder that exists — a silent failure with a misleading
 * message. Both platforms resolve the profile first for this reason.
 */
class ReminderDelivery(
    private val reminderRepo: ReminderRepository,
    private val taskRepo: TaskRepository,
    private val notifier: Notifier,
    /**
     * The lock every reminder change takes, so a delivery cannot retire a row that
     * another owner is changing right now.
     *
     * The delivery is the one owner that acts on a row it did not write: it reads the
     * reminder that fired, shows it, and then deletes it because a one-shot has been
     * shown. The row it deletes is keyed by id — and the task detail slot *edits* a
     * reminder under the same id. So without this lock the delivery could delete the row
     * the user has just changed: the user's new reminder would be gone, and the alarm
     * armed for it would find no row and show nothing.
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
    }

    /**
     * Fire the reminder identified by [reminderId] on behalf of [userId].
     *
     * [userId] is the profile the fire is *charged to*, and it is what the delete is
     * scoped by — matching the alarm key, so a fire cannot retire another profile's row
     * even if the lookup were to return one.
     *
     * A failure to delete is logged and does not change the outcome: the notification was
     * shown, which is what the user was promised. Leaving the row behind means the
     * reminder fires again, which is recoverable; withholding the notification is not.
     */
    suspend fun fire(
        reminderId: ReminderId,
        userId: UserId,
    ): Outcome {
        if (!notifier.isSupported) {
            logger.w { "No notifier on this host; reminder ${reminderId.value} cannot be shown" }
            return Outcome.NoNotifier
        }

        val reminder =
            reminderRepo.get(reminderId) ?: run {
                logger.w { "Reminder not found for the active profile: ${reminderId.value}" }
                return Outcome.NotFound
            }

        val posted = post(reminder, userId)
        if (!posted) {
            logger.w {
                "Failed to post reminder ${reminderId.value}; one-shot reminder row was not deleted " +
                    "(desktop has no automatic retry for missed reminders)"
            }
            return Outcome.NoNotifier
        }

        if (ReminderFireLogic.shouldDeleteAfterFire(reminder)) {
            retire(reminder, userId)
        }
        return Outcome.Posted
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
     */
    suspend fun fireKnown(reminder: Reminder): Outcome {
        if (!notifier.isSupported) {
            logger.w { "No notifier on this host; reminder ${reminder.id.value} cannot be shown" }
            return Outcome.NoNotifier
        }

        val posted = post(reminder, reminder.userId)
        if (!posted) {
            logger.w {
                "Failed to post reminder ${reminder.id.value}; one-shot reminder row was not deleted " +
                    "(desktop has no automatic retry for missed reminders)"
            }
            return Outcome.NoNotifier
        }

        if (ReminderFireLogic.shouldDeleteAfterFire(reminder)) {
            retire(reminder, reminder.userId)
        }
        return Outcome.Posted
    }

    /**
     * Retires a one-shot row — but only the row that actually fired.
     *
     * The row is deleted under the coordinator lock and only if it still says what the
     * fired reminder said: the same fire moment and the same offset. A row that changed
     * in between belongs to whoever changed it — the user picked a new time in the task
     * detail — and deleting it would retire a reminder the user has not seen yet.
     *
     * The comparison is what makes this safe outside this process as well: a delivery
     * that runs in another process (the Desktop `fire-reminder` unit) does not share the
     * lock, and the row is the only thing both processes can agree on.
     */
    private suspend fun retire(
        reminder: Reminder,
        userId: UserId,
    ) {
        reminderMutationCoordinator.mutate {
            // The owner's own row, not the active profile's: a catch-up fire belongs to
            // the profile it was enumerated for, which is not necessarily the active one.
            val current = reminderRepo.get(reminder.id, userId)
            if (current == null) {
                logger.w { "Reminder ${reminder.id.value} was already gone; nothing to retire" }
                return@mutate
            }
            if (current.fireAt != reminder.fireAt || current.offsetMinutes != reminder.offsetMinutes) {
                logger.w {
                    "Reminder ${reminder.id.value} changed since it fired " +
                        "(${current.fireAt} != ${reminder.fireAt}); it was not retired"
                }
                return@mutate
            }
            // `runCatchingCancellable`, not `runCatching`: the latter also swallows
            // CancellationException, which would let a cancelled delete report success.
            runCatchingCancellable { reminderRepo.delete(reminder.id, userId) }
                .onFailure { logger.w { "Failed to delete reminder ${reminder.id.value}: ${it.message}" } }
        }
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
