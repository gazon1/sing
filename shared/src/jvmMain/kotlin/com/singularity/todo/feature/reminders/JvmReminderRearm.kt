package com.singularity.todo.feature.reminders

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository

/**
 * Re-arms every future reminder after the user manager restarts.
 *
 * ## Why this exists at all
 *
 * A `systemd --user` **transient** unit dies with the user manager. Reboot, logout and
 * `systemctl --user daemon-reload` all leave the reminder rows in the database with no
 * timer behind them. Without a re-arm pass, a Desktop reminder works exactly once.
 *
 * This is the Desktop launch-time re-arm pass. It is **not** the same as Android's
 * `ACTION_BOOT_COMPLETED` catch-up: it arms only reminders whose `fireAt` is still in the
 * future and skips reminders that became due while the user manager/app was gone.
 *
 * ## Why it is a function and not a call inside `main`
 *
 * It was originally a private `suspend fun` in `desktopApp/src/main/kotlin/com/singularity/todo/main.kt`, which meant nothing
 * executed it in any test — and the property that actually matters is the one most likely
 * to be broken by an innocent-looking edit.
 *
 * ## The property that matters: one failure must not abort the batch
 *
 * [ReminderScheduler.schedule] throws when `systemd-run` fails, and that is correct: a
 * caller that returns normally believes it armed something. In a *loop*, though, an
 * uncaught throw abandons every reminder after the first failure — so one bad unit becomes
 * every later reminder silently unarmed, and the user finds out at 18:00 when nothing
 * arrives. Each arm is therefore caught individually, reported through [Report.failed],
 * and the loop continues.
 *
 * That trade is deliberate and bounded: a failed arm is loudly counted and logged, not
 * swallowed. The alternative — aborting — is not "stricter", it is just a worse blast
 * radius.
 *
 * ## The property that matters, part two: the row is read again, under the lock
 *
 * The list this pass starts from is a snapshot, and a snapshot says nothing about the
 * moment a reminder fires *now*. Between the snapshot and the arm, the user or the
 * calendar sync can move the reminder — and the move is a change of the row *and* of the
 * timer behind it. A pass that armed the snapshot's moment would then stop the timer of
 * the moved reminder and put a timer for the old moment in its place: the row says one
 * moment, the timer says another, and the delivery — which compares the moment the timer
 * fired for with the moment the row says — drops the notification as superseded. The
 * reminder stays in the database and never fires again.
 *
 * So the row is read again here, and the arm happens with the row that was read, both
 * inside one [ReminderMutationCoordinator] block: the read and the arm are one critical
 * section, and no owner can move the reminder between them. The scheduler cannot do this
 * itself — it does not own the row, so it cannot tell which version of it the caller
 * meant to restore.
 *
 * ## The property that matters, part three: a working timer is left working
 *
 * This pass runs on **every** launch, over reminders that are usually already armed and
 * working. Arming them the way an edit arms a reminder — stop the unit, create it again —
 * destroys a working timer whenever the creation of its successor fails, and the reminder
 * is then left in the database with no alarm behind it: the row says it is set, and it will
 * not arrive.
 *
 * So the pass asks the alarm store what is armed, and arms only what is not: an alarm that
 * is already armed for this reminder and this moment is left exactly as it is. The check
 * and the arm are one call — [JvmReminderArming.ensureArmed] — so nothing can slip between
 * "it is armed" and "it stays armed".
 */
object JvmReminderRearm {
    /** What one re-arm attempt did with one candidate. */
    private enum class ArmOutcome {
        /** The row was there, in the future, and the scheduler armed it. */
        Armed,

        /** The row was there, in the future, and an alarm for it was armed already. */
        AlreadyArmed,

        /** The row is there, but its moment has passed. */
        PastDue,

        /** The row is gone: it was deleted between the snapshot and this attempt. */
        Missing,
    }

    /**
     * What one re-arm pass did.
     *
     * Exists so a caller can log a summary without having to reconstruct it, and so a
     * test can assert on the counts rather than on which calls happened to be made.
     */
    data class Report(
        /** Reminders successfully handed to the scheduler. */
        val armed: Int,
        /** Reminders whose arming threw. The exception is the caller's to log. */
        val failed: List<ReminderId>,
        /** Reminders whose moment has passed: not armed, and not a failure either. */
        val skippedPastDue: Int,
        /**
         * Reminders whose row was gone when it was read again.
         *
         * Deleted between the snapshot and the arm: nothing to arm, and nothing failed.
         */
        val skippedMissing: Int = 0,
        /**
         * Of the armed ones, the ones whose alarm was armed already and was left alone.
         *
         * A launch that re-arms nothing because everything was armed is not a launch that
         * armed nothing, and the two say different things about the state of the host: the
         * first says the timers are there, the second says they are not.
         */
        val alreadyArmed: Int = 0,
        /** Whether the platform supports arming at all. `false` means nothing was attempted. */
        val supported: Boolean,
    ) {
        /**
         * A one-line summary for the launch log.
         *
         * On an unsupported host this says so explicitly rather than reporting zeroes,
         * because "armed nothing" and "cannot arm anything" are different states and only
         * one of them is a problem.
         */
        fun describe(): String =
            when {
                !supported -> {
                    "reminders not armed: this platform cannot schedule them"
                }

                failed.isNotEmpty() -> {
                    "re-armed $armed reminder(s); ${failed.size} FAILED: " +
                        failed.joinToString { it.value }
                }

                else -> {
                    val gone = if (skippedMissing > 0) "; $skippedMissing no longer there" else ""
                    val kept = if (alreadyArmed > 0) " ($alreadyArmed already armed)" else ""
                    "re-armed $armed reminder(s)$kept; $skippedPastDue already past due$gone"
                }
            }
    }

    /**
     * Arm every reminder whose row is there and whose [Reminder.fireAt] is still ahead of
     * [nowEpochMs].
     *
     * [reminders] is the *candidate* list: it says which reminders exist, not when they
     * fire. Every candidate is read again through [repository], under [coordinator], and
     * the arm uses the row that was read — so a reminder that was moved after the
     * snapshot is armed for the moment it has now, not for the moment the snapshot had.
     *
     * Returns without touching anything when the platform reports
     * [ReminderScheduler.isSupported] as `false`. That check is the capability gate doing
     * its job: on a container or an SSH session there is no `systemd --user`, and asking
     * anyway would produce a log full of failures for an operation nobody can perform.
     *
     * [onFailure] is called once per failed arm, with the reminder and its exception. It
     * exists so this class does not need a logger of its own and so a test can observe
     * failures without capturing output.
     */
    suspend fun run(
        scheduler: JvmReminderArming,
        reminders: List<Reminder>,
        nowEpochMs: Long,
        coordinator: ReminderMutationCoordinator,
        repository: ReminderRepository,
        onFailure: (Reminder, Throwable) -> Unit = { _, _ -> },
    ): Report {
        if (!scheduler.isSupported) {
            return Report(
                armed = 0,
                failed = emptyList(),
                skippedPastDue = 0,
                supported = false,
            )
        }

        var armed = 0
        var alreadyArmed = 0
        val failed = mutableListOf<ReminderId>()
        var skippedPastDue = 0
        var skippedMissing = 0

        for (candidate in reminders) {
            // `runCatchingCancellable`, not `runCatching`: the latter also swallows
            // `CancellationException`, which here would mean the app cannot be shut down
            // while it is re-arming. That is a hang, not a batch failure.
            runCatchingCancellable {
                // The read and the arm are one critical section: the row that is armed is
                // the row that was read, and no owner can move the reminder in between.
                coordinator.mutate {
                    val current = repository.get(candidate.id, candidate.userId)
                    when {
                        current == null -> {
                            ArmOutcome.Missing
                        }

                        current.fireAt <= nowEpochMs -> {
                            ArmOutcome.PastDue
                        }

                        else -> {
                            when (scheduler.ensureArmed(current)) {
                                JvmReminderArming.Outcome.AlreadyArmed -> ArmOutcome.AlreadyArmed
                                JvmReminderArming.Outcome.Armed -> ArmOutcome.Armed
                            }
                        }
                    }
                }
            }.onSuccess { outcome ->
                when (outcome) {
                    ArmOutcome.Armed -> {
                        armed += 1
                    }

                    ArmOutcome.AlreadyArmed -> {
                        armed += 1
                        alreadyArmed += 1
                    }

                    ArmOutcome.PastDue -> {
                        skippedPastDue += 1
                    }

                    ArmOutcome.Missing -> {
                        skippedMissing += 1
                    }
                }
            }.onFailure { error ->
                failed += candidate.id
                onFailure(candidate, error)
            }
        }

        return Report(
            armed = armed,
            alreadyArmed = alreadyArmed,
            failed = failed,
            skippedPastDue = skippedPastDue,
            skippedMissing = skippedMissing,
            supported = true,
        )
    }
}
