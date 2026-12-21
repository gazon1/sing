package com.singularity.todo.application.profile

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Finishes the work a profile delete owed, when the application starts.
 *
 * ## Why the work can be left over at all
 *
 * The deletion of a profile is two things: the rows, which a transaction undoes, and
 * the work that waits for those rows to be gone — the drafts of the profile, which
 * live in the settings store and cannot be un-deleted by a rollback. The work waits
 * for the commit, and a process that dies between the commit and the work leaves it
 * undone.
 *
 * The obligation itself is a row, written in the transaction of the delete, so the
 * work is not lost with the process — it is only *undone* with it. This class is
 * where that row is picked up again.
 *
 * ## Why it is not a job
 *
 * There is nothing to schedule: the work is a few writes against a table that is
 * almost always empty, and it has to happen before the user meets the app — a
 * profile that is gone with its drafts still in the store is a profile the user can
 * still lose work in. The attachment files have a journal of their own and are
 * processed by the reset itself; this is the counterpart for the drafts.
 *
 * ## Idempotency
 *
 * [start] may be called more than once, and the work it does is safe to repeat: the
 * obligation is removed only after the drafts are gone, and clearing the drafts of a
 * profile that has none is a no-op.
 */
class ProfileCleanupRecovery(
    private val coordinator: ProfileContentResetCoordinator,
    private val scope: CoroutineScope,
    private val logger: Logger = Logger.withTag("ProfileCleanupRecovery"),
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
) {
    /** Guards [start] against a second run; the work is idempotent, but the run is not free. */
    private var started = false

    /**
     * Runs the work that is still owed. Safe to call on every app start.
     *
     * The failure of the run is reported and swallowed: an obligation that cannot be
     * paid is still in the journal, and the next start will try again — a start that
     * crashed the process would take the other obligations with it.
     */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            runCatchingCancellable {
                coordinator.resumePendingObligations()
            }.onFailure { error ->
                logger.e(error) { "The pending profile cleanup could not be finished" }
                crashReporter.report(error, "profile_cleanup.recovery_failed")
            }
        }
    }
}
