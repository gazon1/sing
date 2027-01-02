package com.singularity.todo.core.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Runs one job from the [BackgroundJobCatalog].
 *
 * ## Why a single generic worker rather than one worker class per job
 *
 * WorkManager needs a `ListenableWorker` *class*, but common code cannot name one per job —
 * that would put `androidx.work` in commonMain. So the job id travels in the input data and
 * the catalogue resolves it here, which keeps the catalogue in common code and the
 * WorkManager types in androidMain.
 *
 * ## Re-arming
 *
 * A wall-clock schedule is realised as a one-shot that re-enqueues its own successor. So
 * after running, this worker asks the scheduler for the next occurrence. `JobSchedule` is
 * encoded in the input data so the worker can do that without holding scheduler state.
 *
 * Retry: exponential back-off, capped by [MAX_ATTEMPTS] in the request built by
 * [AndroidBackgroundWorkScheduler]. The cap matters — a permanently broken database must
 * stop burning battery, not retry forever.
 */
class BackgroundJobWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params),
    KoinComponent {
    private val catalog: BackgroundJobCatalog by inject()
    private val scheduler: BackgroundWorkScheduler by inject()
    private val crashReporter: CrashReportingPort by inject()
    private val log = Logger.withTag("BackgroundJobWorker")

    @Suppress("TooGenericExceptionCaught") // see KDoc: a thrown body must become a retry
    override suspend fun doWork(): Result {
        val jobId =
            inputData.getString(KEY_JOB_ID)
                ?: return Result.failure().also { log.e { "worker started with no job id" } }
        val job = catalog.find(jobId) ?: return notFound(jobId)

        val outcome =
            try {
                job.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e(e) { "$jobId failed" }
                crashReporter.report(e, "background_job.failed")
                JobOutcome.Failed(e)
            }

        // Re-arm before returning, so a retry does not stack a second copy of the schedule.
        val encoded = inputData.getString(KEY_SCHEDULE)
        if (encoded != null) {
            scheduler.scheduleNext(jobId, JobScheduleCodec.decode(encoded))
        }

        return when (outcome) {
            is JobOutcome.Success -> {
                log.d { "$jobId: success" }
                Result.success()
            }

            is JobOutcome.Skipped -> {
                log.d { "$jobId: skipped (${outcome.reason})" }
                Result.success()
            }

            is JobOutcome.Failed -> {
                crashReporter.report(outcome.error, "background_job.failed")
                retryOrFail()
            }

            // A permanent failure is terminal: the same attempt would produce the same
            // answer, so retrying it spends the battery to learn nothing. WorkManager's
            // own attempt cap would eventually stop it, but it would take four attempts
            // and a wake-up each to arrive at the conclusion the job already reached.
            is JobOutcome.FailedPermanently -> {
                crashReporter.report(outcome.error, "background_job.failed_permanently")
                Result.failure()
            }
        }
    }

    /**
     * A job id with no catalogue entry.
     *
     * Failures rather than success: a removed or renamed job that returned success would
     * re-arm forever on the same missing id, and the logs would show a healthy worker.
     */
    private fun notFound(jobId: String): Result {
        log.e { "no background job with id '$jobId'" }
        return Result.failure()
    }

    private fun retryOrFail(): Result = if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_SCHEDULE = "job_schedule"
        const val MAX_ATTEMPTS = 4
    }
}
