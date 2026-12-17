package com.singularity.todo.feature.reminders

/**
 * The narrow arming contract the Desktop launch-time re-arm needs.
 *
 * ## Why this is not [ReminderScheduler]
 *
 * [ReminderScheduler.schedule] answers one question: *arm this reminder*. It says
 * nothing about what is already armed, so a caller that only wants the reminder armed
 * has no way to ask whether it already is — and the re-arm pass is exactly such a
 * caller: it runs on **every** app launch, over reminders that are usually already
 * armed and working.
 *
 * Asking "is it already armed?" is a question only the alarm store can answer, and the
 * Desktop alarm store is systemd: one transient timer unit per reminder, whose command
 * line says which reminder and which moment it is armed for. Android has no such
 * question — its alarm for a reminder id is replaced by the next
 * `setExactAndAllowWhileIdle` — so the Android backend is not asked it and the Android
 * alarm contract does not change.
 *
 * ## Why the question matters, and what a wrong answer costs
 *
 * The re-arm used to arm every future reminder by stopping the same-named unit and
 * creating it again. Stopping first is what `systemd-run` requires — it refuses to
 * create a unit whose name is taken — and it is exactly what destroys a working timer
 * when the replacement then fails: the old timer is gone, the new one was never
 * created, and the row is still in the database saying the reminder is set. The user
 * finds out at the reminder's hour that nothing arrived.
 *
 * So the re-arm asks first. A timer that is already armed **for this reminder and this
 * moment** is left exactly as it is: nothing is stopped, nothing is created, and a
 * transient failure of systemd cannot take a working timer away.
 */
interface ReminderArming : ReminderScheduler {
    /**
     * Makes sure an alarm for [reminder] is armed, without destroying one that already is.
     *
     * The implementation inspects the platform's alarm store first:
     *
     * - an alarm already armed for **this reminder and this moment** is left alone;
     * - an alarm for another moment (or another reminder) is replaced;
     * - no alarm at all is created;
     * - an alarm whose state could **not** be established is neither kept nor replaced —
     *   the platform does not know, and unknown is not absent;
     * - an alarm whose **delivery is already in flight** is left alone — the delivery of a
     *   reminder that is running right now must not be killed to make room for a re-arm.
     *
     * Throws when the reminder could not be armed. A caller that returns normally
     * believes the reminder has an alarm; a failed attempt is not an armed reminder.
     */
    suspend fun ensureArmed(reminder: Reminder): ReminderArming.Outcome

    /** What an [ensureArmed] call achieved. */
    sealed interface Outcome {
        /**
         * An alarm for this reminder and this moment was armed already, and was left alone.
         *
         * Distinct from [Armed] because the two say different things about the platform:
         * one says a timer now exists, the other says one was there all along and was not
         * touched. A re-arm pass reports both, because re-arming forty reminders and
         * finding forty of them already armed are different facts about a launch.
         */
        data object AlreadyArmed : Outcome

        /** The reminder has an alarm now: it was created, or it replaced another one. */
        data object Armed : Outcome
    }
}
