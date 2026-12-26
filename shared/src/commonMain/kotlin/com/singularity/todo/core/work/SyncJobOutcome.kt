package com.singularity.todo.core.work

import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.toAppError
import com.singularity.todo.core.sync.SyncOutcome

/**
 * The mapping from a sync cycle's outcome to the background-work result contract.
 *
 * ## Why this is a function and not a `when` inside the job
 *
 * The mapping is the answer to "what should the scheduler do about this failure", and the
 * answer differs per platform: WorkManager counts attempts itself, the KMP WorkManager
 * backend asks for a retry or a terminal failure. What must not differ is *which* failures
 * are permanent — that is a property of the failure, not of the platform. So the
 * classification lives here, once, and the platforms translate the two kinds of failure
 * into their own mechanism.
 *
 * ## The classification
 *
 * - **Permanent** — the server refused the work ([AppError.Rejected]: an unsupported
 *   protocol version, a refused batch) or the request was malformed
 *   ([AppError.Validation]). The same attempt produces the same answer, so retrying spends
 *   the user's battery to learn nothing.
 * - **Retryable** — everything else: a network that was down ([AppError.Network]), a
 *   database that was momentarily unavailable ([AppError.Persistence]), a session that was
 *   not there yet ([AppError.Unauthorized]) and the unclassified remainder
 *   ([AppError.Unknown]). The work is intact and a later attempt may well succeed.
 */
internal fun SyncOutcome.toJobOutcome(): JobOutcome =
    when (this) {
        is SyncOutcome.Completed -> {
            val failure = push.exceptionOrNull() ?: pull.exceptionOrNull()
            if (failure == null) {
                JobOutcome.Success
            } else {
                // A partial failure is still a failure: one half of the cycle did not land,
                // and reporting success would let the caller stand down.
                failure.toJobFailure()
            }
        }

        // NothingToDo means no active sync scope (signed out or no profile), or the
        // coordinator was closed. Nothing was attempted, so nothing failed: the work is
        // intact and the scheduler has nothing to retry.
        is SyncOutcome.NothingToDo -> {
            JobOutcome.Skipped("nothing to do")
        }

        // The cycle could not start — in practice a local read failed, so the patches are
        // still queued and nothing has been lost. The work is intact, not lost: a retryable
        // failure, not a terminal one.
        is SyncOutcome.CouldNotStart -> {
            error.toJobFailure()
        }
    }

/**
 * The failure of a sync attempt, classified for the scheduler.
 *
 * The error is wrapped into an [AppError] first: the sync layer already speaks that
 * taxonomy, and a raw throwable would hide the classification the caller needs.
 */
internal fun Throwable.toJobFailure(): JobOutcome {
    val appError = toAppError()
    return when (appError) {
        is AppError.Rejected, is AppError.Validation -> JobOutcome.FailedPermanently(appError)

        is AppError.NotFound,
        is AppError.Unauthorized,
        is AppError.Persistence,
        is AppError.Network,
        is AppError.Unknown,
        -> JobOutcome.Failed(appError)
    }
}
