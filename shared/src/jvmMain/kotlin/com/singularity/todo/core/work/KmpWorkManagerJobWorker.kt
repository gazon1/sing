package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult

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
 * ## The successor is armed before the work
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
 */
internal class KmpWorkManagerJobWorker(
    private val job: BackgroundJob,
    private val armSuccessor: suspend (jobId: String, payload: JobSchedulePayload) -> Unit,
    private val crashReporter: CrashReportingPort,
    private val logger: Logger = Logger.withTag("KmpWorkManagerJob"),
) : Worker {
    override suspend fun doWork(
        input: String?,
        env: WorkerEnvironment,
    ): WorkerResult {
        val payload = JobSchedulePayloadCodec.decode(input.orEmpty())
        armSuccessor(job.id, payload)
        val outcome =
            runCatchingCancellable { job.run() }.fold(
                onSuccess = { it },
                onFailure = { failure ->
                    // The library turns an exception into a worker failure; reporting it
                    // here keeps the crash dashboard in step with what the Android worker
                    // reports.
                    logger.e(failure) { "${job.id} failed" }
                    crashReporter.report(failure, "background_job.failed")
                    JobOutcome.Failed(failure)
                },
            )
        log(outcome)
        return outcome.toWorkerResult()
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
    private val armSuccessor: suspend (jobId: String, payload: JobSchedulePayload) -> Unit,
    private val crashReporter: CrashReportingPort,
    private val logger: Logger = Logger.withTag("KmpWorkManagerJob"),
) : WorkerFactory {
    override fun createWorker(workerClassName: String): Worker? =
        catalog.find(workerClassName)?.let { job ->
            KmpWorkManagerJobWorker(
                job = job,
                armSuccessor = armSuccessor,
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
