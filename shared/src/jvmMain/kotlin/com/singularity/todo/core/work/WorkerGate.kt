package com.singularity.todo.core.work

import kotlinx.coroutines.Job

/**
 * The answer the adapter gives the worker that asks whether it may do the work.
 *
 * ## Why there are four answers and not two
 *
 * A registration is a promise that *this* generation of *this* schedule may do the work.
 * The promise can be broken while the worker waits: the schedule may be replaced, or the
 * job may be cancelled. The worker therefore asks the adapter whether its registration
 * is still the current one — and the answer is not a yes or a no, because the adapter may
 * not know: the backend may be unreachable, and "the backend could not say" is not
 * "nothing is registered".
 *
 * So the answers are the states:
 *
 * - [Current] — the registration is the current chain of its job: the work may run, and
 *   the chain may arm its successor.
 * - [Replaced] — the registration was replaced or cancelled: the work must not run, and
 *   the chain must not continue itself. The registration ends as it is: there is nothing
 *   left to do for it.
 * - [Unknown] — the adapter cannot say which chain is current: the work must not run
 *   either, because it might be a replaced one, and the registration is retried so that
 *   the question is asked again with a backend that answers.
 * - [ArmFailed] — the chain is the current one, but its successor could not be armed:
 *   the work must not run either, because a work that runs without a successor ends the
 *   schedule silently. A failure that may pass is retried; a refusal that will not pass
 *   is terminal, and the schedule is reported as lost.
 */
internal sealed interface ExecutionVerdict {
    /** The registration is the current one: the work may run. */
    data object Current : ExecutionVerdict

    /** The registration was replaced or cancelled: the work must not run. */
    data object Replaced : ExecutionVerdict

    /** The adapter cannot tell which chain is current: the work must not run yet. */
    data class Unknown(val reason: String) : ExecutionVerdict

    /**
     * The successor of the chain could not be armed.
     *
     * The work does not run: the successor is armed *before* the work, so that a crash
     * or a terminal failure does not end the schedule — and a work that runs without a
     * successor ends the schedule anyway, only silently.
     *
     * [permanent] tells the two failures apart: a backend that is busy or a storage that
     * is momentarily unavailable is worth another attempt, while a request the backend
     * refuses is not — retrying it would spend the user's battery to arrive at the same
     * answer.
     */
    data class ArmFailed(val reason: String, val permanent: Boolean) : ExecutionVerdict
}

/**
 * What the worker tells the adapter, and what the adapter answers.
 *
 * The worker asks before it does the work — the check and the work are two steps, and
 * only the first one is the adapter's. The worker also hands over the coroutine it runs
 * in, because a cancellation of the job has to reach the work that is running: the
 * backend does not confirm the cancellation of a running work item, so the adapter
 * does not leave the running work to that answer.
 *
 * The two halves are functions rather than an interface the adapter implements: the
 * adapter is a public class, and a public class cannot expose an internal type in a
 * public member.
 */
internal class WorkerGate(
    /**
     * The verdict on the registration of the job that carries the payload, taken before
     * the work runs.
     *
     * The worker is the coroutine of the worker: it is registered here, so that a
     * cancellation of the job can cancel the work that is running.
     */
    val begin: suspend (jobId: String, payload: JobSchedulePayload, worker: Job) -> ExecutionVerdict,
    /** The worker is done: the registration of the worker is dropped. */
    val end: suspend (jobId: String, worker: Job) -> Unit,
)

/**
 * The cancellation the application asked for: the job is cancelled, not failed.
 *
 * The backend does not confirm the cancellation of a running work item — it answers
 * `WORK_ITEM_CURRENTLY_EXECUTING` — so the adapter stops the work itself, and it stops
 * it with this cancellation. The marker is what tells the two kinds of cancellation
 * apart: the one the application asked for ends the registration without a retry, and
 * the one that came from the outside is propagated, because it is not the application's
 * to swallow.
 */
internal class WorkCancelledByApplication(jobId: String) :
    kotlinx.coroutines.CancellationException("The background job '$jobId' was cancelled.")

/**
 * Whether this cancellation is the one the application asked for.
 *
 * The cause chain is walked, because the cancellation that reaches the work is the one
 * the coroutine that ran it was cancelled with — and that is the cause of the
 * cancellation, not the cancellation itself.
 */
internal fun kotlinx.coroutines.CancellationException.isTheApplicationsCancellation(): Boolean {
    var cause: Throwable? = this
    val seen = mutableSetOf<Throwable>()
    while (cause != null && seen.add(cause)) {
        if (cause is WorkCancelledByApplication) return true
        cause = cause.cause
    }
    return false
}
