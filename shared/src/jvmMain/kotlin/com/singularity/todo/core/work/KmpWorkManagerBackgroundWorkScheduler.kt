package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.background.domain.Worker
import dev.brewkits.kmpworkmanager.background.domain.WorkerEnvironment
import dev.brewkits.kmpworkmanager.background.domain.WorkerFactory
import dev.brewkits.kmpworkmanager.background.domain.WorkerResult
import dev.brewkits.kmpworkmanager.jvm.JvmBackend
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Clock

/**
 * JVM implementation of [BackgroundWorkScheduler] backed by the published KMP WorkManager
 * JVM backend. Sing's jobs still enter through their own [BackgroundJob.run]; the library is
 * only the execution/scheduling substrate.
 *
 * Sync work enters through [com.singularity.todo.core.sync.SyncCoordinator] via [SyncPushJob]
 * and [com.singularity.todo.core.sync.SyncRepository]; the library worker invokes
 * [BackgroundJob.run], which for sync delegates to SyncCoordinator.
 */
class KmpWorkManagerBackgroundWorkScheduler(
    private val catalog: BackgroundJobCatalog,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val logger: Logger = Logger.withTag("KmpWorkManagerBackgroundWork"),
    private val zone: TimeZone = TimeZone.currentSystemDefault(),
    private val crashReporter: CrashReportingPort,
) : BackgroundWorkScheduler {
    private val workerKey = "sing-background-job"

    private val schedulerRef = AtomicReference<KmpWorkManagerBackgroundWorkScheduler?>(null)

    private val workerFactory =
        SingWorkerFactory(catalog, schedulerRef, crashReporter)

    private val backend = JvmBackend(clock = java.time.Clock.systemUTC(), scope = scope)

    private val runtime =
        runBlocking {
            BackendRuntime.create(backend, workerFactory, scope = scope)
        }

    init {
        schedulerRef.set(this)
    }

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        val job = requireJob(jobId)
        scope.launch(CoroutineName("bg-schedule-$jobId")) {
            when (schedule) {
                JobSchedule.OnDemand -> {
                    runNow(jobId)
                }

                is JobSchedule.Periodic -> {
                    runtime.operations.enqueue(
                        BackendTaskRequest(
                            id = jobId,
                            trigger = TaskTrigger.Periodic(schedule.interval.inWholeMilliseconds),
                            workerKey = workerKey,
                            constraints = Constraints(),
                            policy = ExistingPolicy.KEEP,
                            inputJson = encodeInput(jobId, schedule),
                        ),
                    )
                }

                is JobSchedule.Daily, is JobSchedule.Weekly -> {
                    val delay =
                        JobScheduleMath.delayUntil(schedule, clock.now().toLocalDateTime(zone), zone)
                    runtime.operations.enqueue(
                        BackendTaskRequest(
                            id = jobId,
                            trigger = TaskTrigger.OneTime(delay.inWholeMilliseconds),
                            workerKey = workerKey,
                            constraints = Constraints(),
                            policy = ExistingPolicy.KEEP,
                            inputJson = encodeInput(jobId, schedule),
                        ),
                    )
                }
            }
            @Suppress("UNUSED_EXPRESSION")
            job
        }
    }

    override fun cancel(jobId: String) {
        requireJob(jobId)
        scope.launch(CoroutineName("bg-cancel-$jobId")) {
            runtime.operations.cancel(jobId)
        }
    }

    override fun runNow(jobId: String) {
        requireJob(jobId)
        scope.launch(CoroutineName("bg-now-$jobId")) {
            // Register an on-demand task when none exists; KEEP leaves an existing schedule
            // (periodic or wall-clock) untouched, matching BackgroundWorkScheduler.runNow.
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = jobId,
                    trigger = TaskTrigger.OneTime(0),
                    workerKey = workerKey,
                    constraints = Constraints(),
                    policy = ExistingPolicy.KEEP,
                    inputJson = encodeInput(jobId, JobSchedule.OnDemand),
                ),
            )
            runtime.operations.runNow(BackendRunNowRequest(jobId))
        }
    }

    private fun requireJob(jobId: String): BackgroundJob =
        catalog.find(jobId)
            ?: throw IllegalArgumentException(
                "No background job with id '$jobId'. Register it in the catalogue before scheduling.",
            )

    private fun encodeInput(
        jobId: String,
        schedule: JobSchedule,
    ): String = "$jobId\n${encodeSchedule(schedule)}"

    private class SingWorkerFactory(
        private val catalog: BackgroundJobCatalog,
        private val schedulerRef: AtomicReference<KmpWorkManagerBackgroundWorkScheduler?>,
        private val crashReporter: CrashReportingPort,
    ) : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? {
            if (workerClassName != "sing-background-job") return null
            return SingWorker(catalog, schedulerRef, crashReporter)
        }
    }

    private class SingWorker(
        private val catalog: BackgroundJobCatalog,
        private val schedulerRef: AtomicReference<KmpWorkManagerBackgroundWorkScheduler?>,
        private val crashReporter: CrashReportingPort,
    ) : Worker {
        @Suppress("TooGenericExceptionCaught")
        override suspend fun doWork(
            inputJson: String?,
            environment: WorkerEnvironment,
        ): WorkerResult {
            val parts = inputJson?.split("\n", limit = 2) ?: emptyList()
            val jobId = parts.getOrNull(0) ?: return WorkerResult.Failure("missing job id")
            val job =
                catalog.find(jobId)
                    ?: return WorkerResult.Failure("unknown job id '$jobId'")
            val outcome =
                try {
                    job.run()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loggerFor(jobId).e(e) { "$jobId failed" }
                    crashReporter.report(e, "background_job.failed")
                    JobOutcome.Failed(e)
                }
            val encodedSchedule = parts.getOrNull(1)
            if (encodedSchedule != null && encodedSchedule != "ondemand") {
                schedulerRef.get()?.scheduleNext(jobId, decodeSchedule(encodedSchedule))
            }
            return when (outcome) {
                is JobOutcome.Success -> WorkerResult.Success()
                is JobOutcome.Skipped -> WorkerResult.Success(outcome.reason)
                is JobOutcome.Failed -> WorkerResult.Retry(outcome.error.message ?: "failed", attemptCap = 4)
            }
        }

        override fun close() {}

        private fun loggerFor(jobId: String) =
            co.touchlab.kermit.Logger
                .withTag("KmpWorkManagerBackgroundWork")
    }
}

private fun encodeSchedule(schedule: JobSchedule): String =
    when (schedule) {
        JobSchedule.OnDemand -> "ondemand"
        is JobSchedule.Periodic -> "periodic:${schedule.interval.inWholeMilliseconds}"
        is JobSchedule.Daily -> "daily:${schedule.atHour}:${schedule.atMinute}"
        is JobSchedule.Weekly -> "weekly:${schedule.dayOfWeek.ordinal}:${schedule.atHour}:${schedule.atMinute}"
    }

private fun decodeSchedule(encoded: String): JobSchedule {
    val parts = encoded.split(":")
    return when (parts.firstOrNull()) {
        "daily" -> {
            val hour = parts.getOrNull(1)?.toIntOrNull()
            val minute = parts.getOrNull(2)?.toIntOrNull()
            if (hour != null && minute != null) JobSchedule.Daily(hour, minute) else JobSchedule.OnDemand
        }

        "weekly" -> {
            val ordinal = parts.getOrNull(1)?.toIntOrNull()
            val hour = parts.getOrNull(2)?.toIntOrNull()
            val minute = parts.getOrNull(3)?.toIntOrNull()
            val day =
                kotlinx.datetime.DayOfWeek.entries
                    .getOrNull(ordinal ?: -1)
            if (day != null && hour != null &&
                minute != null
            ) {
                JobSchedule.Weekly(day, hour, minute)
            } else {
                JobSchedule.OnDemand
            }
        }

        "periodic" -> {
            val ms = parts.getOrNull(1)?.toLongOrNull()
            if (ms != null) JobSchedule.Periodic(kotlin.time.Duration.parse("${ms}ms")) else JobSchedule.OnDemand
        }

        else -> {
            JobSchedule.OnDemand
        }
    }
}
