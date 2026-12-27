package com.singularity.todo.feature.tasks.domain.util

/**
 * The words a refused reminder is made of.
 *
 * A reminder is a promise of a notification, and there are four ways the
 * promise cannot be kept: the notifications are off, the host cannot arm an
 * alarm, the task has no moment to count back from, or the moment has already
 * passed. Every owner of a reminder refuses in those four cases, and the
 * person who meets the refusal should read the same sentence whichever owner
 * refused them — so the sentences live here, once.
 *
 * The words are plain strings read at the point of refusal, and not resource
 * strings: the read of a compose resource hops to another dispatcher, which
 * takes the refusal off the clock the slot tests settle on, and a refusal the
 * tests cannot see is a refusal nothing can pin down.
 */
object ReminderRefusals {
    /**
     * Shown when no notification can appear.
     *
     * The delivery half is read before the scheduling half: the scheduler's
     * capability is the conjunction of the two, and a host whose notifications
     * are off must not be told that it cannot schedule reminders — that hides
     * the cause the person can act on.
     */
    const val NOTIFICATIONS_OFF = "A reminder needs notifications to be on"

    /**
     * Shown when the host cannot arm an alarm at all.
     *
     * A desktop without a systemd user session cannot keep the promise.
     */
    const val UNSUPPORTED =
        "Reminders are not available on this desktop (requires a systemd user session and notification support)."

    /**
     * Shown when the reminder cannot be created because the task has no due
     * date.
     *
     * The offset counts back from the due moment, and a task without a date
     * has no such moment: a reminder created anyway would fire at once.
     */
    const val MISSING_DUE_DATE = "A reminder needs a due date to count back from"

    /**
     * Shown when the chosen offset places the reminder's fire moment at or
     * before the current time.
     *
     * Neither platform scheduler arms a past-due reminder, so persisting one
     * would store a row that can never notify.
     */
    const val PAST_DUE = "That reminder time is already in the past"
}
