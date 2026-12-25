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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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

    private val runtimeDeferred = CompletableDeferred<BackendRuntime>()

    private val runtimeInitStarted =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    init {
        schedulerRef.set(this)
    }

    private fun startRuntimeIfNeeded() {
        if (runtimeInitStarted.compareAndSet(false, true)) {
            scope.launch(CoroutineName("bg-runtime-init")) {
                try {
                    runtimeDeferred.complete(
                        BackendRuntime.create(backend, workerFactory, scope = scope),
                    )
                } catch (e: CancellationException) {
                    runtimeDeferred.completeExceptionally(e)
                    throw e
                } catch (e: RuntimeException) {
                    runtimeDeferred.completeExceptionally(e)
                }
            }
        }
    }

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        val job = requireJob(jobId)
        scope.launch(CoroutineName("bg-schedule-$jobId")) {
            val runtime = awaitRuntime() ?: return@launch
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
                            inputJson = "$jobId\n${JobScheduleCodec.encode(schedule)}",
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
                            inputJson = "$jobId\n${JobScheduleCodec.encode(schedule)}",
                        ),
                    )
                }
            }
            @Suppress("UNUSED_EXPRESSION")
            job
        }
    }

    override fun scheduleNext(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireJob(jobId)
        scope.launch(CoroutineName("bg-schedule-next-$jobId")) {
            val runtime = awaitRuntime() ?: return@launch
            when (schedule) {
                JobSchedule.OnDemand -> {
                    runNow(jobId)
                }

                is JobSchedule.Periodic -> {
                    Unit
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
                            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP,
                            inputJson = "$jobId\n${JobScheduleCodec.encode(schedule)}",
                        ),
                    )
                }
            }
        }
    }

    override fun cancel(jobId: String) {
        scope.launch(CoroutineName("bg-cancel-$jobId")) {
            val runtime = awaitRuntime() ?: return@launch
            runtime.operations.cancel(jobId)
        }
    }

    override fun runNow(jobId: String) {
        requireJob(jobId)
        scope.launch(CoroutineName("bg-now-$jobId")) {
            val runtime = awaitRuntime() ?: return@launch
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

    private suspend fun awaitRuntime(): BackendRuntime? {
        startRuntimeIfNeeded()
        return try {
            runtimeDeferred.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            logger.e(e) { "background runtime unavailable" }
            crashReporter.report(e, "background_runtime.unavailable")
            null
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
    ): String = "$jobId\n${JobScheduleCodec.encode(schedule)}"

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
            val parts = inputJson?.split("\n", limit = 2).orEmpty()
            val jobId = parts.getOrNull(0) ?: return WorkerResult.Failure("missing job id")
            val job =
                catalog.find(jobId)
                    ?: return WorkerResult.Failure("unknown job id '$jobId'")
            var thrown = false
            val outcome =
                try {
                    job.run()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    thrown = true
                    loggerFor().e(e) { "$jobId failed" }
                    crashReporter.report(e, "background_job.failed")
                    JobOutcome.Failed(e)
                }
            val encodedSchedule = parts.getOrNull(1)
            if (encodedSchedule != null && encodedSchedule != "ondemand") {
                try {
                    schedulerRef.get()?.scheduleNext(jobId, JobScheduleCodec.decode(encodedSchedule))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    loggerFor().e(e) { "$jobId re-arm failed" }
                    crashReporter.report(e, "background_job.rearm_failed")
                }
            }
            return when (outcome) {
                is JobOutcome.Success -> {
                    WorkerResult.Success()
                }

                is JobOutcome.Skipped -> {
                    WorkerResult.Success(outcome.reason)
                }

                is JobOutcome.Failed -> {
                    if (!thrown) {
                        loggerFor().e(outcome.error) { "$jobId failed" }
                        crashReporter.report(outcome.error, "background_job.failed")
                    }
                    WorkerResult.Retry(outcome.error.message ?: "failed", attemptCap = 4)
                }
            }
        }

        override fun close() = Unit

        private fun loggerFor() =
            co.touchlab.kermit.Logger
                .withTag("KmpWorkManagerBackgroundWork")
    }
}
