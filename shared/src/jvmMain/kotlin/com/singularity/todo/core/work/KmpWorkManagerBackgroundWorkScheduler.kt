package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendCapability
import dev.brewkits.kmpworkmanager.backend.BackendRecurrenceRequest
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRunNowRequest
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.RecurrenceRule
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock

/**
 * JVM implementation of [BackgroundWorkScheduler] backed by the published KMP WorkManager
 * JVM backend (`kmpworkmanager-jvm` v4.1.0).
 *
 * The library is the **execution substrate** and nothing else: it owns the timers, the
 * single-flight slot and the retry loop, while every job still runs through
 * [BackgroundJob.run]. Sync work enters through [SyncPushJob] and leaves through
 * `SyncRepository` / `SyncCoordinator`; this class never sees a sync policy, a cursor or an
 * idempotency rule.
 *
 * ## Why the wall-clock schedules use the backend's calendar recurrence
 *
 * `JobSchedule.Daily` and `JobSchedule.Weekly` name a wall-clock time ("every day at
 * 04:20"). The JVM backend owns exactly that shape: `JvmBackend.enqueueRecurrence` takes a
 * [RecurrenceRule] plus the zone the rule is read in, and the engine derives the next
 * boundary from the clock after every run - strictly after now, no catch-up burst, the same
 * arithmetic Sing's own [JobScheduleMath] performs.
 *
 * The obvious alternative - arm a one-shot and re-arm it with
 * `ExistingPolicy.QUEUE_ONE_FOLLOW_UP` - is **wrong for this shape**, and the reason is in the
 * published engine, not in this adapter: a follow-up plan is rewritten to
 * `JvmSchedule.OneShot(0)`, i.e. *the delay of the request is dropped*. A successor asked
 * for "tomorrow at 04:20" therefore runs **immediately** after the worker exits, and a worker
 * that re-arms itself produces a tight chain of immediate executions instead of one run per
 * day. `ExistingPolicy.QUEUE_ONE_FOLLOW_UP` is the right policy for "something happened,
 * run once more as soon as the current run is over"; it is not a wall-clock schedule.
 *
 * So the successor of a daily/weekly job is the backend's own recurrence, and the worker's
 * re-arm is an idempotent `KEEP` of that registration: it never creates a second one and
 * never moves the boundary.
 *
 * The re-arm is still **awaited**: the worker does not return before the backend has answered
 * it. The boundary of the next run is derived by the backend from the clock it is given once
 * the run is over - that is the engine's own loop, and the adapter does not second-guess it -
 * but the *registration* that owns the successor is confirmed while the worker is still
 * running, and a re-arm the backend refuses turns into a retry instead of a silent loss.
 *
 * ## Ordering
 *
 * Every public call is submitted to a per-job-id command lane, and the lane executes the
 * commands of one id in the order they arrived. `schedule` followed by `cancel` ends with the
 * work cancelled; `cancel` followed by `runNow` ends with the explicit run honoured. Lanes of
 * different ids are independent - a slow job never delays another one. The lane carries
 * *commands*, not work: the work itself is scheduled by the backend.
 *
 * ## What the JVM backend cannot do
 *
 * The backend declares no `NETWORK_CONSTRAINTS` capability and refuses a request that asks
 * for one with `BackendResult.Unsupported(NETWORK_CONSTRAINTS)`. `BackgroundJob.requiresNetwork`
 * is therefore **not** honoured here: a job that needs a connection runs whether the host has
 * one or not. That is a real gap against the Android contract (WorkManager's
 * `NetworkType.CONNECTED`) and it is not papered over: the adapter logs it once, and the job
 * itself has to cope with a failed cycle (see `SyncPushJob`, which reports a failed cycle as
 * `JobOutcome.Failed` and lets the retry policy deal with it).
 *
 * The backend also keeps everything in memory: an armed schedule does not survive the
 * process, and a boundary missed while the process was closed is not replayed. That is the
 * documented behaviour of the JVM backend and matches the honest limits of the previous
 * in-process scheduler.
 *
 * ## The backend needs `kotlinx-datetime` 0.6.x
 *
 * The published `kmpworkmanager-core` v4.1.0 is compiled against `kotlinx-datetime` 0.6.1 and
 * its recurrence arithmetic still calls `kotlinx.datetime.Instant` - the class that 0.8.0
 * removed. On a 0.8.0 classpath the recurrence loop dies with a `NoClassDefFoundError` the
 * moment it computes its first boundary, and the daily and weekly schedules then never fire:
 * the task stays `Enqueued` and nothing runs. The application therefore resolves
 * `kotlinx-datetime` to the `0.8.0-0.6.x-compat` build JetBrains publishes for exactly this
 * case - the 0.8.0 code with the 0.6.x API restored - and the version lives in one place,
 * `gradle/libs.versions.toml`. Raising it to a plain 0.8.0 again breaks the daily and weekly
 * schedules of the desktop app, silently.
 */
class KmpWorkManagerBackgroundWorkScheduler(
    private val catalog: BackgroundJobCatalog,
    private val clock: Clock,
    private val scope: CoroutineScope,
    logger: Logger = Logger.withTag("KmpWorkManagerBackgroundWork"),
    zone: TimeZone = TimeZone.currentSystemDefault(),
    crashReporter: CrashReportingPort,
    backend: JvmBackend = JvmBackend(clock = JavaClockAdapter(clock), scope = scope),
) : BackgroundWorkScheduler {
    private val workerKey = WORKER_KEY

    private val workerFactory = SingWorkerFactory()

    /** The commands that talk to the backend. */
    private val commands =
        KmpWorkManagerCommands(
            scope = scope,
            logger = logger,
            zone = zone,
            crashReporter = crashReporter,
            backend = backend,
            workerFactory = workerFactory,
        )

    /** One command lane per job id; the lanes of different ids never touch each other. */
    private val lanes = HashMap<String, CommandLane>()

    /**
     * The lock of the lanes.
     *
     * A lane is created, used and dropped under this lock, so a command never lands in a lane
     * that has just been removed - and two commands of one id never end up in two lanes.
     */
    private val laneLock = Any()

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        submit(jobId) { commands.arm(jobId, schedule) }
    }

    override fun scheduleNext(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        submit(jobId) {
            commands.execute("background_job.rearm_failed") { commands.rearm(jobId, schedule) }
        }
    }

    override fun cancel(jobId: String) {
        submit(jobId) { commands.cancel(jobId) }
    }

    override fun runNow(jobId: String) {
        requireRegistered(jobId)
        submit(jobId) { commands.arm(jobId, JobSchedule.OnDemand) }
    }

    /**
     * An id that is not in the catalogue is a programming error, not a no-op.
     *
     * The check happens *before* the command is queued, so the caller learns about the
     * mistake at the call site instead of in a log line nobody reads.
     */
    private fun requireRegistered(jobId: String) {
        requireNotNull(catalog.find(jobId)) {
            "No background job with id '$jobId'. Register it in the catalogue before scheduling."
        }
    }

    /**
     * Puts a command into the lane of its job id.
     *
     * The submission happens on the calling thread, so the order of the lanes is the order of
     * the public calls - not the order the dispatcher happens to run them in.
     */
    private fun submit(
        jobId: String,
        command: suspend () -> Unit,
    ) {
        synchronized(laneLock) {
            val lane =
                lanes.getOrPut(jobId) {
                    CommandLane(
                        jobId = jobId,
                        scope = scope,
                        execute = { block -> commands.execute("background_command.failed", block) },
                        lock = laneLock,
                        onIdle = { idle -> lanes.remove(jobId, idle) },
                    )
                }
            lane.submit(command)
        }
    }

    /**
     * How many job ids currently hold a serialization state.
     *
     * A lane that ran out of commands is dropped, so a job id that is never used again does
     * not keep an entry alive for the lifetime of the process. The number is a resource
     * measure, not a behaviour: it exists for the test that watches the lanes go away.
     */
    internal fun activeLaneCount(): Int = synchronized(laneLock) { lanes.size }

    /**
     * The re-arm of a worker, awaited by that worker.
     *
     * The command travels through the lane of the job id, so a re-arm cannot overtake a
     * cancellation or a run-now that was asked for earlier. The answer arrives even when the
     * re-arm failed: a worker that waits for an answer that never comes is a worker that
     * never finishes.
     */
    private suspend fun rearmOutcome(
        jobId: String,
        schedule: JobSchedule?,
    ): Boolean {
        if (schedule == null || schedule is JobSchedule.OnDemand) return true
        val outcome = CompletableDeferred<Boolean>()
        submit(jobId) {
            // The answer arrives even when the re-arm failed: a worker that waits for an
            // answer that never comes is a worker that never finishes.
            val rearmed =
                commands
                    .execute("background_job.rearm_failed") {
                        commands.rearm(jobId, schedule)
                    }.getOrDefault(false)
            outcome.complete(rearmed)
        }
        return outcome.await()
    }

    /** One worker for every job: the job id travels in the input, like it does on Android. */
    private inner class SingWorkerFactory : WorkerFactory {
        override fun createWorker(workerClassName: String): Worker? =
            if (workerClassName == workerKey) SingWorker() else null
    }

    /**
     * Runs one job and asks for its successor before it returns.
     *
     * The re-arm is awaited: the worker does not finish before the backend has confirmed the
     * successor, and a re-arm that failed turns into a retry instead of a quiet success.
     */
    private inner class SingWorker : Worker {
        @Suppress("TooGenericExceptionCaught") // see the KDoc: a thrown body must become a retry
        override suspend fun doWork(
            input: String?,
            env: WorkerEnvironment,
        ): WorkerResult {
            val parts = input?.split("\n", limit = 2).orEmpty()
            val jobId = parts.getOrNull(0) ?: return WorkerResult.Failure("missing job id")
            val job = catalog.find(jobId) ?: return WorkerResult.Failure("unknown job id '$jobId'")
            val outcome =
                try {
                    job.run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A thrown exception is the same answer as a failed outcome. The failure
                    // is reported once, below, under the same key - not here and there.
                    JobOutcome.Failed(e)
                }
            val schedule = parts.getOrNull(1)?.let { JobScheduleCodec.decode(it) }
            val rearmed = rearmOutcome(jobId, schedule)
            if (!rearmed) {
                return WorkerResult.Retry(
                    "the successor of '$jobId' was not armed",
                    attemptCap = MAX_ATTEMPTS,
                )
            }
            return when (outcome) {
                is JobOutcome.Success -> {
                    WorkerResult.Success()
                }

                is JobOutcome.Skipped -> {
                    WorkerResult.Success(outcome.reason)
                }

                is JobOutcome.Failed -> {
                    commands.reportJobFailure(outcome.error)
                    WorkerResult.Retry(outcome.error.message ?: "failed", attemptCap = MAX_ATTEMPTS)
                }
            }
        }

        override fun close() = Unit
    }

    internal companion object {
        /** The worker key every job of this adapter is registered under. */
        const val WORKER_KEY = "sing-background-job"

        /** The floor of the SPI for periodic work; a shorter interval is clamped, not rejected. */
        const val MIN_PERIODIC_INTERVAL_MS = 15L * 60L * 1000L

        /** How many times a failing job is attempted, the same cap the Android worker uses. */
        const val MAX_ATTEMPTS = 4
    }
}

/**
 * The commands the adapter sends to the backend.
 *
 * Every command can fail, and a failure nobody hears about is a schedule that silently does
 * not exist. The failures are reported once - the log line and the crash report describe one
 * event - and a cancellation is not a failure: it is the owner going away, and it propagates
 * to the coroutine that is going away with it.
 */
internal class KmpWorkManagerCommands(
    private val scope: CoroutineScope,
    private val logger: Logger,
    private val zone: TimeZone,
    private val crashReporter: CrashReportingPort,
    private val backend: JvmBackend,
    private val workerFactory: WorkerFactory,
) {
    /** The runtime, created once and shared by every command. */
    private val runtimeDeferred = CompletableDeferred<BackendRuntime?>()

    private val runtimeInitStarted = AtomicBoolean(false)

    /**
     * The jobs the caller cancelled.
     *
     * A cancelled job must stay cancelled: a re-arm that arrived after the cancellation would
     * otherwise register the task again, because the backend treats a cancelled registration
     * as absent and arms whatever arrives next. The marker lives in the adapter because the
     * decision "this job is cancelled" is the caller's, not the backend's.
     */
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs one command and reports its failure exactly once.
     *
     * The cancellation is not a failure and is never swallowed: it propagates, so the command
     * that was cancelled does not look like a command that failed.
     */
    @Suppress("TooGenericExceptionCaught") // A command can fail with any exception; see the KDoc.
    suspend fun <T> execute(
        issueKey: String,
        command: suspend () -> T,
    ): Result<T> =
        try {
            Result.success(command())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure(e, issueKey)
            Result.failure(e)
        }

    /** Arms a schedule. */
    suspend fun arm(
        jobId: String,
        schedule: JobSchedule,
    ) {
        val wasCancelled = cancelled.remove(jobId)
        val runtime = awaitRuntime() ?: return
        when (schedule) {
            JobSchedule.OnDemand -> runNowOnBackend(runtime, jobId, wasCancelled)
            is JobSchedule.Periodic -> armPeriodic(runtime, jobId, schedule)
            is JobSchedule.Daily, is JobSchedule.Weekly -> armRecurrence(jobId, schedule, "background_command.failed")
        }
    }

    /** Cancels the work of a job. An id the backend does not know is a safe no-op. */
    suspend fun cancel(jobId: String) {
        cancelled.add(jobId)
        val runtime = awaitRuntime() ?: return
        handleResult(runtime.operations.cancel(jobId), jobId)
    }

    /**
     * Arms the successor of a job that has just run.
     *
     * A periodic job owns its cadence and an on-demand job has no successor: only the
     * wall-clock schedules are re-armed, and their successor is the backend's recurrence.
     * A cancelled job is not re-armed - the cancellation is the caller's last word.
     */
    suspend fun rearm(
        jobId: String,
        schedule: JobSchedule,
    ): Boolean {
        if (cancelled.contains(jobId)) {
            logger.d { "$jobId was cancelled; no successor is armed" }
            return true
        }
        if (awaitRuntime() == null) return false
        return when (schedule) {
            JobSchedule.OnDemand -> true
            is JobSchedule.Periodic -> true
            is JobSchedule.Daily, is JobSchedule.Weekly -> armRecurrence(jobId, schedule, "background_job.rearm_failed")
        }
    }

    /**
     * The runtime, created once and shared by every command.
     *
     * A runtime that cannot come up is reported once and remembered: the commands that wait
     * for it fail instead of waiting forever, and the failure is not reported a second time.
     */
    private suspend fun awaitRuntime(): BackendRuntime? {
        if (runtimeInitStarted.compareAndSet(false, true)) {
            scope.launch(CoroutineName("bg-runtime-init")) {
                try {
                    // The runtime is created through the same path as every other
                    // command, so a failure to create it is reported the same way: once,
                    // with the log line and the crash report describing one event.
                    val runtime =
                        execute("background_runtime.unavailable") {
                            BackendRuntime.create(backend, workerFactory, scope = scope)
                        }.getOrNull()
                    runtimeDeferred.complete(runtime)
                    if (runtime != null &&
                        !runtime.backendCapabilities.supports(BackendCapability.NETWORK_CONSTRAINTS)
                    ) {
                        logger.w {
                            "the JVM backend cannot gate work on connectivity: " +
                                "a job that requires the network runs whether the host has one or not"
                        }
                    }
                } finally {
                    // A runtime that never came up must not leave the waiters waiting.
                    runtimeDeferred.complete(null)
                }
            }
        }
        return runtimeDeferred.await()
    }

    /**
     * Arms an interval-shaped schedule.
     *
     * The interval belongs to the periodic trigger of the backend: the engine measures the
     * next run from the end of the previous one, and no successor is armed by this adapter.
     * The first run happens after one full period, which is what WorkManager does for a
     * periodic request and what the previous in-process scheduler did.
     */
    private suspend fun armPeriodic(
        runtime: BackendRuntime,
        jobId: String,
        schedule: JobSchedule.Periodic,
    ) {
        val intervalMs =
            maxOf(schedule.interval.inWholeMilliseconds, KmpWorkManagerBackgroundWorkScheduler.MIN_PERIODIC_INTERVAL_MS)
        val result =
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = jobId,
                    trigger =
                        TaskTrigger.Periodic(
                            intervalMs = intervalMs,
                            initialDelayMs = 0,
                            runImmediately = false,
                        ),
                    workerKey = KmpWorkManagerBackgroundWorkScheduler.WORKER_KEY,
                    inputJson = inputOf(jobId, schedule),
                    constraints = Constraints(),
                    policy = ExistingPolicy.KEEP,
                ),
            )
        handleResult(result, jobId)
    }

    /**
     * Arms a wall-clock schedule.
     *
     * The recurrence is the backend's: the rule, the zone and the boundary calculation live
     * there, and the engine re-derives the boundary after every run. This is also the re-arm
     * the worker asks for, which is why it is idempotent - a `KEEP` of an armed registration
     * changes nothing, and a registration that is gone is armed again.
     */
    private fun armRecurrence(
        jobId: String,
        schedule: JobSchedule,
        issueKey: String,
    ): Boolean {
        val rule = recurrenceRule(schedule) ?: return true
        val result =
            backend.enqueueRecurrence(
                BackendRecurrenceRequest(
                    id = jobId,
                    rule = rule,
                    zone = zone,
                    workerKey = KmpWorkManagerBackgroundWorkScheduler.WORKER_KEY,
                    inputJson = inputOf(jobId, schedule),
                    constraints = Constraints(),
                    policy = ExistingPolicy.KEEP,
                ),
            )
        return handleResult(result, jobId, issueKey)
    }

    /**
     * The wall-clock rule of a schedule, or null when the schedule has no wall-clock shape.
     *
     * The rule is built here and not by the caller: an impossible wall-clock time is refused
     * by the rule itself, and the refusal belongs to the command that asked for it.
     */
    private fun recurrenceRule(schedule: JobSchedule): RecurrenceRule? =
        when (schedule) {
            is JobSchedule.Daily -> {
                RecurrenceRule.Daily(schedule.atHour, schedule.atMinute)
            }

            // The published rule names the weekday with `java.time.DayOfWeek`; both
            // enums are ISO (Monday first), so the name is the mapping.
            is JobSchedule.Weekly -> {
                RecurrenceRule.Weekly(
                    dayOfWeek = java.time.DayOfWeek.valueOf(schedule.dayOfWeek.name),
                    hour = schedule.atHour,
                    minute = schedule.atMinute,
                )
            }

            JobSchedule.OnDemand, is JobSchedule.Periodic -> {
                null
            }
        }

    /**
     * Runs a job now, without touching its schedule.
     *
     * The backend refuses a run-now for a task it does not know and for a task that was
     * cancelled; both are answered by registering the job as a one-shot and letting the
     * backend run it. The schedule of an *armed* job is never touched - that is the point of
     * a run-now, and the backend guarantees it.
     */
    private suspend fun runNowOnBackend(
        runtime: BackendRuntime,
        jobId: String,
        wasCancelled: Boolean,
    ) {
        val receipt = runtime.operations.runNow(BackendRunNowRequest(jobId))
        when (receipt) {
            is BackendResult.Success -> {
                logger.d { "$jobId: run now ${receipt.value.disposition}" }
            }

            is BackendResult.Rejected -> {
                if (receipt.reason == RejectionReason.UNKNOWN_TASK || wasCancelled) {
                    armOnDemand(runtime, jobId)
                } else {
                    reportFailure(rejectionAsFailure(receipt, jobId), "background_command.failed")
                }
            }

            is BackendResult.Unsupported -> {
                reportFailure(unsupportedAsFailure(receipt, jobId), "background_command.failed")
            }

            is BackendResult.Failure -> {
                reportFailure(receipt.cause, "background_command.failed")
            }
        }
    }

    /** Registers a job that the backend does not know yet, so that it can run once. */
    private suspend fun armOnDemand(
        runtime: BackendRuntime,
        jobId: String,
    ) {
        val result =
            runtime.operations.enqueue(
                BackendTaskRequest(
                    id = jobId,
                    trigger = TaskTrigger.OneTime(0),
                    workerKey = KmpWorkManagerBackgroundWorkScheduler.WORKER_KEY,
                    inputJson = inputOf(jobId, JobSchedule.OnDemand),
                    constraints = Constraints(),
                    policy = ExistingPolicy.KEEP,
                ),
            )
        handleResult(result, jobId)
    }

    /**
     * The result of one backend command.
     *
     * A command that the backend refused is a failure of the command, and it is reported -
     * a refused enqueue that nobody hears about is a schedule that silently does not exist.
     */
    private fun handleResult(
        result: BackendResult<*>,
        jobId: String,
        issueKey: String = "background_command.failed",
    ): Boolean {
        when (result) {
            is BackendResult.Success -> {
                logger.d { "$jobId: the backend accepted the command" }
                return true
            }

            is BackendResult.Rejected -> {
                reportFailure(rejectionAsFailure(result, jobId), issueKey)
            }

            is BackendResult.Unsupported -> {
                reportFailure(unsupportedAsFailure(result, jobId), issueKey)
            }

            is BackendResult.Failure -> {
                reportFailure(result.cause, issueKey)
            }
        }
        return false
    }

    /** Reports a failed job: one log line and one crash report for one failure. */
    fun reportJobFailure(error: Throwable) {
        reportFailure(error, "background_job.failed")
    }

    /** One report per failure: the log line and the crash report describe the same event. */
    private fun reportFailure(
        error: Throwable,
        issueKey: String,
    ) {
        logger.e(error) { "background work failed: $issueKey" }
        crashReporter.report(error, issueKey)
    }

    private fun rejectionAsFailure(
        rejection: BackendResult.Rejected,
        jobId: String,
    ): Throwable =
        IllegalStateException(
            "the backend rejected the command for '$jobId': ${rejection.reason} ${rejection.message}",
        )

    private fun unsupportedAsFailure(
        unsupported: BackendResult.Unsupported,
        jobId: String,
    ): Throwable =
        IllegalStateException(
            "the backend does not support ${unsupported.capability} for '$jobId': ${unsupported.message}",
        )

    private fun inputOf(
        jobId: String,
        schedule: JobSchedule,
    ): String = "$jobId\n${JobScheduleCodec.encode(schedule)}"
}

/**
 * The lane of one job id.
 *
 * A lane is a queue of *commands*, not a queue of work: the work is scheduled by the
 * backend, and the lane only decides in which order the backend is asked to do things.
 * It lives in the injected scope, so cancelling the owner cancels the lane with it.
 */
internal class CommandLane(
    private val jobId: String,
    private val scope: CoroutineScope,
    private val execute: suspend (suspend () -> Unit) -> Unit,
    private val lock: Any,
    private val onIdle: (CommandLane) -> Unit,
) {
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val started = AtomicBoolean(false)

    /** The commands that were submitted and are not finished yet. */
    private val pending = AtomicInteger(0)

    /**
     * Puts a command into the lane.
     *
     * The runner starts with the first command: a lane nobody uses costs nothing, and the
     * commands of one id keep the order they were submitted in. The count of the commands
     * and the removal of an idle lane happen under the lock, so a command can never land in
     * a lane that is on its way out.
     */
    fun submit(command: suspend () -> Unit) {
        synchronized(lock) {
            pending.incrementAndGet()
            if (started.compareAndSet(false, true)) {
                scope.launch(CoroutineName("bg-lane-$jobId")) {
                    while (true) {
                        val queued = commands.receive()
                        var idle = false
                        try {
                            execute { queued() }
                        } finally {
                            idle =
                                synchronized(lock) {
                                    pending.decrementAndGet()
                                    if (pending.get() == 0) {
                                        // Nothing is left for this id: the lane gives its
                                        // place back, so the state of an id nobody uses any
                                        // more does not outlive the work it ordered.
                                        onIdle(this@CommandLane)
                                        true
                                    } else {
                                        false
                                    }
                                }
                        }
                        if (idle) return@launch
                    }
                }
            }
            commands.trySend(command)
        }
    }
}

/**
 * The application's clock, as the [java.time.Clock] the JVM backend reads.
 *
 * The backend derives the boundary of a wall-clock recurrence from this clock, so it has to
 * be the *same* clock the rest of the adapter uses: a second, independent time source would
 * let the schedule and the boundary disagree.
 */
internal class JavaClockAdapter(private val clock: Clock, private val zone: ZoneId = ZoneOffset.UTC) :
    java.time.Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): java.time.Clock = JavaClockAdapter(clock, zone)

    override fun instant(): java.time.Instant = java.time.Instant.ofEpochMilli(clock.now().toEpochMilliseconds())
}
