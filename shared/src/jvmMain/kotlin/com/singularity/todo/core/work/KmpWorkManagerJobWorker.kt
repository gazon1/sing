package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * The worker the desktop scheduler runs for one [BackgroundJob].
 *
 * ## The worker key is the job id
 *
 * The library resolves a worker by its key, and the key is what a registration carries.
 * Sing's worker identity is the job id — the same string the catalogue resolves and the
 * same string the port's methods take — so the key *is* the job id. A renamed job is
 * then a key the factory cannot resolve, and the backend reports the registration as
 * unresolved work instead of running it blindly.
 *
 * ## The check comes before the work, and the successor is armed before it too
 *
 * A recurring schedule is a chain of one-shot registrations, and each one arms its
 * successor *before* it does the work. Two things depend on that order:
 *
 * - a crash in the middle of the job does not end the schedule — the successor is
 *   already armed, and the next start finds it;
 * - a job that fails terminally does not end the schedule either. The library deletes
 *   the registration of a work item that failed for good, so a schedule that lived in
 *   that one registration would die with it. The successor is a registration of its
 *   own, and it survives.
 *
 * The successor is armed with the *keep* policy under an id that names the generation
 * it belongs to, so a retry of the same generation arms the same successor instead of
 * a second one.
 *
 * ## The worker asks whether it may run at all
 *
 * A registration that was replaced — or a job that was cancelled — must not do the work:
 * the side effect of a schedule the user has already changed is the thing a replacement
 * is meant to prevent. So the worker asks the [gate] before it does anything, and the
 * answer is the same check that decides whether the chain may arm its successor: the
 * registration is the current chain of its job, or it is not.
 *
 * The gate also holds the coroutine of the worker while the work runs, so that a
 * cancellation of the job reaches the work: the backend does not *confirm* the
 * cancellation of a running work item, and the adapter does not leave the running work
 * to that answer.
 *
 * ## The work runs in a coroutine of the worker's own
 *
 * The coroutine the worker registers is *not* the coroutine the library runs the worker
 * in: the work runs in a child of it, and only that child is cancelled. The difference
 * matters for what happens to the registration afterwards.
 *
 * The library's own coroutine is the claim of the work item: the engine believes the work
 * is running, and it keeps believing it until the worker answers. A cancellation that
 * killed that coroutine would leave the registration claimed with nothing running — and
 * the engine, which finds a claim whose lease expired, would claim it again and run the
 * work a second time. The work the user cancelled would run anyway.
 *
 * So the work runs in a coroutine that belongs to the worker, the cancellation reaches
 * that coroutine, and the worker *answers*: a work item that the application cancelled is
 * a success — the work is over, the registration is over, and there is nothing to retry.
 * A failure would be retried, and a cancellation that killed the claim would be replayed.
 * Neither is what a cancellation is.
 *
 * A cancellation that did not come from the application — the library closing the claim,
 * the process going down — is still propagated, and it is still not a failure.
 */
internal class KmpWorkManagerJobWorker(
    private val job: BackgroundJob,
    private val gate: WorkerGate,
    private val crashReporter: CrashReportingPort,
    private val logger: Logger = Logger.withTag("KmpWorkManagerJob"),
) : Worker {
    // The cancellation the application asked for is not rethrown: it is the answer of
    // the worker. The rule asks for the rethrow because a swallowed cancellation is
    // usually a lost one; here the work item ends as a success on purpose, and a
    // cancellation that did *not* come from the application is rethrown as the rule
    // wants.
    @Suppress("NoSwallowedCancellation")
    override suspend fun doWork(
        input: String?,
        env: WorkerEnvironment,
    ): WorkerResult {
        val payload =
            when (val decoded = JobSchedulePayloadCodec.decode(input.orEmpty())) {
                is DecodedJobSchedulePayload.Valid -> {
                    decoded.payload
                }

                is DecodedJobSchedulePayload.Invalid -> {
                    return unreadablePayload(decoded.reason)
                }
            }
        // The coroutine of the work: a child of the library's coroutine, so that the
        // library's cancellation reaches the work, and a coroutine of its own, so that
        // the application's cancellation reaches the work without killing the claim.
        val worker = Job(currentCoroutineContext()[Job])
        try {
            // The gate has the last word before the work: a registration that may not
            // run does not run, and the work item ends as the gate says it ends.
            val refusal = refuse(job.id, payload, worker)
            if (refusal != null) return refusal
            val outcome = runTheWork(worker)
            log(outcome)
            return outcome.toWorkerResult()
        } catch (cancellation: CancellationException) {
            if (!cancellation.isTheApplicationsCancellation()) throw cancellation
            // The application cancelled the job: the work stopped, and the work item is
            // over. It is a success and not a failure — a failure would be retried, and
            // the work the user cancelled would run again.
            logger.d { "${job.id}: the work was cancelled by the application" }
            return WorkerResult.Success("${job.id}: the work was cancelled by the application")
        } finally {
            // The registration of the worker is given back even when the work was
            // cancelled: a cancelled worker must not leave a dead coroutine behind.
            withContext(NonCancellable) {
                worker.complete()
                gate.end(job.id, worker)
            }
        }
    }

    /**
     * The answer of the gate, or null when the work may run.
     *
     * The three refusals are the three states a registration can be in when it wakes
     * up: it was replaced, the adapter cannot say which chain is current, or its chain
     * could not arm its successor. None of them does the work.
     */
    private suspend fun refuse(
        jobId: String,
        payload: JobSchedulePayload,
        worker: Job,
    ): WorkerResult? =
        when (val verdict = gate.begin(jobId, payload, worker)) {
            ExecutionVerdict.Replaced -> {
                // The registration is not the current one any more: the schedule was
                // replaced or the job was cancelled while the worker waited. There is
                // nothing left to do for it, and doing the work would be the side
                // effect the replacement exists to prevent.
                logger.d { "$jobId: the registration was replaced; the work was not done" }
                WorkerResult.Success("$jobId: the registration was replaced; the work was not done")
            }

            is ExecutionVerdict.Unknown -> {
                // The adapter cannot say which chain is current, so the work does not
                // run: it might be a replaced one. The registration is retried, and the
                // question is asked again with a backend that answers.
                logger.w { "$jobId: the current chain is unknown (${verdict.reason}); the work is not done yet" }
                WorkerResult.Retry(
                    reason = verdict.reason,
                    delayMs = RETRY_DELAY_MS,
                    attemptCap = MAX_ATTEMPTS,
                )
            }

            is ExecutionVerdict.ArmFailed -> {
                armFailure(jobId, verdict)
            }

            ExecutionVerdict.Current -> {
                logger.d { "$jobId: the registration is the current chain; the work runs" }
                null
            }
        }

    /**
     * The answer of a chain that could not arm its successor.
     *
     * The chain is the current one, but its successor could not be armed. The work does
     * not run: the successor is armed before the work, and a work that runs without a
     * successor ends the schedule silently.
     *
     * A failure that may pass is retried — the attempt arms the same successor under the
     * same id, so the retry does not add a second one. A refusal that will not pass is
     * terminal: the registration ends, and the chain is over.
     */
    private fun armFailure(
        jobId: String,
        verdict: ExecutionVerdict.ArmFailed,
    ): WorkerResult =
        if (verdict.permanent) {
            logger.e { "$jobId: the successor of the chain was not armed (${verdict.reason}); the chain ends here" }
            WorkerResult.Failure("the successor of the chain was not armed: ${verdict.reason}")
        } else {
            logger.w { "$jobId: the successor of the chain was not armed (${verdict.reason}); the work waits" }
            WorkerResult.Retry(
                reason = verdict.reason,
                delayMs = RETRY_DELAY_MS,
                attemptCap = MAX_ATTEMPTS,
            )
        }

    /**
     * The answer of a registration whose payload cannot be read.
     *
     * The registration carries something this scheduler cannot read. It is persisted
     * state, so it may be damaged: the work does not run — it would run outside the
     * schedule it was armed for — and the successor is not armed, because a chain that
     * cannot be read cannot continue itself. The damage is reported rather than hidden
     * in a log.
     */
    private fun unreadablePayload(reason: String): WorkerResult {
        logger.e { "${job.id}: the payload of the registration is not readable ($reason)" }
        crashReporter.report(
            IllegalStateException("The payload of the registration of '${job.id}' is not readable: $reason"),
            "background_job.payload_invalid",
        )
        return WorkerResult.Failure("the payload of the registration is not readable: $reason")
    }

    /**
     * Runs the job in the coroutine of the worker, so that a cancellation of the job
     * reaches the work itself.
     *
     * The coroutine of the worker is the *only* thing that is cancelled when the job is
     * cancelled: the library's coroutine — the claim of the work item — keeps running,
     * so that the worker can answer and the registration can end.
     *
     * The job is the application's own code and it may throw anything; the rule asks for
     * a specific exception, and a job that throws a checked one would then take the
     * worker down with it. A cancellation is not swallowed — it is rethrown below — and
     * it is not a crash either: it is not reported as one.
     */
    @Suppress("NoSwallowedCancellation", "TooGenericExceptionCaught")
    private suspend fun runTheWork(worker: Job): JobOutcome {
        val scope = CoroutineScope(currentCoroutineContext().minusKey(Job) + worker)
        return try {
            scope.async { job.run() }.await()
        } catch (failure: Throwable) {
            // The library turns an exception into a worker failure; reporting it here
            // keeps the crash dashboard in step with what the Android worker reports. A
            // cancellation is not one of them: it is propagated, and a cancellation is
            // not a crash.
            if (failure is CancellationException) throw failure
            logger.e(failure) { "${job.id} failed" }
            crashReporter.report(failure, "background_job.failed")
            JobOutcome.Failed(failure)
        }
    }

    private fun log(outcome: JobOutcome) {
        when (outcome) {
            is JobOutcome.Success -> {
                logger.d { "${job.id}: success" }
            }

            is JobOutcome.Skipped -> {
                logger.d { "${job.id}: skipped (${outcome.reason})" }
            }

            is JobOutcome.Failed -> {
                logger.e(outcome.error) { "${job.id}: failed (${outcome.error.message})" }
            }

            is JobOutcome.FailedPermanently -> {
                logger.e(outcome.error) { "${job.id}: failed permanently (${outcome.error.message})" }
            }
        }
    }
}

/**
 * The factory that resolves a job id to the worker that runs it.
 *
 * The library resolves a worker by its key, and the key of a Sing job is its id. A job the
 * catalogue does not know is not run: the backend keeps the registration as unresolved
 * work instead, so a renamed job is reported rather than executed blindly.
 */
internal class CatalogWorkerFactory(
    private val catalog: BackgroundJobCatalog,
    private val gate: WorkerGate,
    private val crashReporter: CrashReportingPort,
    private val logger: Logger = Logger.withTag("KmpWorkManagerJob"),
) : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? =
        catalog.find(workerClassName)?.let { job ->
            KmpWorkManagerJobWorker(
                job = job,
                gate = gate,
                crashReporter = crashReporter,
                logger = logger,
            )
        }

    override fun supportedWorkerKeys(): Set<String> = catalog.all().map { it.id }.toSet()
}

/**
 * The mapping from a job outcome to the library's worker result.
 *
 * The library counts attempts itself, so the two kinds of failure become two different
 * worker results: a failure that may still succeed is a [WorkerResult.Retry] with the
 * attempt cap the desktop scheduler always used, and a failure a retry cannot fix is a
 * [WorkerResult.Failure], which ends the registration.
 *
 * A skipped job is a success: "auto backup is disabled" is not an error, and turning it
 * into a failure would make the scheduler retry a decision that will not change.
 */
internal fun JobOutcome.toWorkerResult(): WorkerResult =
    when (this) {
        is JobOutcome.Success -> {
            WorkerResult.Success()
        }

        is JobOutcome.Skipped -> {
            WorkerResult.Success("skipped: $reason")
        }

        is JobOutcome.Failed -> {
            WorkerResult.Retry(
                reason = error.message ?: "the job failed",
                delayMs = RETRY_DELAY_MS,
                attemptCap = MAX_ATTEMPTS,
            )
        }

        is JobOutcome.FailedPermanently -> {
            WorkerResult.Failure(error.message ?: "the job failed and a retry cannot fix it")
        }
    }

/** How long the scheduler waits before the next attempt of a failed job. */
internal const val RETRY_DELAY_MS: Long = 30_000

/** How many times a failed job is attempted in total, the original attempt included. */
internal const val MAX_ATTEMPTS: Int = 4

/**
 * The retry budget a registration carries when the failure does not name one.
 *
 * Zero means "no budget": the failure that cannot be fixed ends the work item with
 * its first attempt. The backend of v4.2.1 reads this budget of the registration when
 * the answer of the worker carries no attempt cap, and it is the only lever that
 * backend has to say *terminal* — the failures that may pass carry their own cap
 * ([MAX_ATTEMPTS]), which the backend prefers over this budget.
 *
 * ADR: `docs/decisions/2027-01-02-a-failure-that-cannot-be-fixed-ends-the-desktop-work-item.md`.
 */
internal const val NO_IMPLICIT_RETRIES: Int = 0
