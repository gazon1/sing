package com.singularity.todo.core.work

import androidx.room3.RoomDatabase
import co.touchlab.kermit.Logger
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock

/**
 * JVM implementation of [BackgroundWorkScheduler] backed by the published KMP WorkManager
 * durable JVM backend (`kmpworkmanager-jvm-durable` v4.2.1).
 *
 * The library is the **execution substrate** and nothing else: it owns the timers, the
 * single-flight slot and the retry loop, while every job still runs through
 * [BackgroundJob.run]. Sync work enters through [SyncPushJob] and leaves through
 * `SyncRepository` / `SyncCoordinator`; this class never sees a sync policy, a cursor or an
 * idempotency rule.
 *
 * ## Where the schedule lives
 *
 * The backend is **Room-backed**: the scheduler state is kept in tables the backend creates
 * inside the *application's own* database — the [RoomDatabase] the application hands over.
 * The application owns that database and its lifecycle; the backend owns the scheduler
 * tables, the scheduler transactions and the single-owner lease. Closing this scheduler
 * does not close the database: the backend never closes a database it was given, and the
 * application closes its own database in its own order — after the scheduler is closed.
 *
 * The consequence the old in-process scheduler never had: an armed schedule survives the
 * exit of the application. The next start finds the chain armed, and the work runs at its
 * boundary.
 *
 * ## Why every schedule is a chain of one-shot registrations
 *
 * The backend can express a repeating schedule natively, and this adapter does not use it.
 * A native periodic registration is *one* row that the engine re-arms after every run — and
 * the row is deleted when the work fails for good. A schedule that lives in that one row
 * therefore dies with the first terminal failure: a sync that the server rejects once would
 * never sync again on that desktop, with nothing in the logs to say why.
 *
 * So a schedule is a chain: every registration is a one-shot that fires at a known instant
 * and arms its successor *before* it does the work. The successor is a registration of its
 * own, so a crash in the middle of the job, a terminal failure, or a restart of the
 * application all leave the schedule armed.
 *
 * ## How a schedule survives a retry
 *
 * The id of a registration names the generation it belongs to: `bg-<job>@<schedule>@<due of
 * the generation that armed it>`. The successor of a generation is therefore always the same
 * registration, whatever the attempt count is — a retry arms the same successor under the
 * same id, and the *keep* policy leaves the armed timer alone instead of adding a second
 * one.
 *
 * ## What the port's methods mean here
 *
 * - [schedule] arms the schedule if it is not armed yet, and keeps the armed timer if it is.
 *   A *different* schedule for the same job replaces the old chain, so a job never runs on
 *   two schedules at once.
 * - [scheduleNext] completes the chain only when nothing is armed at all — the worker arms
 *   the successor itself, so an external re-arm is a no-op in the normal case.
 * - [cancel] cancels every registration of the job, pending and running.
 * - [runNow] enqueues an immediate execution under its own registration, so the periodic
 *   schedule of the same job is untouched. Two immediate requests collapse into one: the
 *   library keeps exactly one follow-up per registration.
 *
 * ## The network is not a constraint here
 *
 * The backend declares no `NETWORK_CONSTRAINTS` capability and refuses a request that asks
 * for one — the desktop has no operating system behind it that could be asked about the
 * connectivity (kmpworkmanager #61 is still open). The job's own `requiresNetwork` is
 * therefore **not** mapped onto a constraint: a job that needs the network and cannot reach
 * it fails with that error, and the failure is retried under the retry policy below. The
 * application never treats an unknown network state as a connected one; it simply does not
 * claim the network is up. Nothing here completes a *successful* network operation on an
 * offline host, because the network operation itself is what fails.
 *
 * ## Ordering
 *
 * Every public call is submitted to a per-job-id command lane, and the lane executes the
 * commands of one id in the order they arrived. `schedule` followed by `cancel` ends with the
 * work cancelled; `cancel` followed by `runNow` ends with the explicit run honoured. Lanes of
 * different ids are independent - a slow job never delays another one. The lane carries
 * *commands*, not work: the work itself is scheduled by the backend.
 *
 * The worker that arms a successor runs on the backend's own coroutine, so the lane's order
 * says nothing about it. The decision to arm and the arming itself therefore run under one
 * lock per job id, and the lock is what makes a cancellation final: the generation that is
 * running when the user cancels stays alive until it finishes, and it is that generation
 * that would arm the successor — so the cancellation disarms the job, and a disarmed job
 * arms nothing.
 *
 * ## The backend needs `kotlinx-datetime` 0.6.x
 *
 * The published `kmpworkmanager-core` v4.2.1 is compiled against `kotlinx-datetime` 0.6.1 and
 * its time utilities still call `kotlinx.datetime.Instant` — the class that 0.8.0 removed. On
 * a 0.8.0 classpath the backend dies with a `NoClassDefFoundError` the moment it computes a
 * boundary, and the schedules then never fire. The application therefore resolves
 * `kotlinx-datetime` to the `0.8.0-0.6.x-compat` build JetBrains publishes for exactly this
 * case - the 0.8.0 code with the 0.6.x API restored - and the version lives in one place,
 * `gradle/libs.versions.toml`. Raising it to a plain 0.8.0 again breaks the schedules of the
 * desktop app, silently.
 */
class KmpWorkManagerBackgroundWorkScheduler(
    private val catalog: BackgroundJobCatalog,
    database: RoomDatabase,
    clock: Clock,
    scope: CoroutineScope,
    crashReporter: CrashReportingPort,
    logger: Logger = Logger.withTag("KmpWorkManagerBackgroundWork"),
    zone: TimeZone = TimeZone.currentSystemDefault(),
) : BackgroundWorkScheduler {
    /** The names, the deadlines and the armed state of the schedules. */
    private val plan = SchedulerPlan(clock = clock, zone = zone)

    /** The backend runtime, created on first use and closed once. */
    private val runtime =
        RuntimeHolder(
            scope = scope,
            catalog = catalog,
            database = database,
            clock = clock,
            armSuccessor = { jobId: String, payload: JobSchedulePayload -> armSuccessor(jobId, payload) },
            logger = logger,
            crashReporter = crashReporter,
        )

    /** The arms of the schedules: what is armed, what is cancelled, what is left behind. */
    private val armer = SchedulerArmer(runtime = runtime, plan = plan)

    /** Whether this scheduler has been closed. Read by the paths that must not act any more. */
    private val closed = AtomicBoolean(false)

    /** One command lane per job id; the lanes of different ids never touch each other. */
    private val lanes =
        CommandLanes(
            scope = scope,
            logger = logger,
            crashReporter = crashReporter,
            acceptsCommands = { !closed.get() && scope.isActive },
            onFailure = { failure -> runtime.report(failure, "background_command.failed") },
        )

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        lanes.submit(jobId) { armer.armSchedule(jobId, schedule, replace = true) }
    }

    override fun scheduleNext(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        lanes.submit(jobId) { armer.armSchedule(jobId, schedule, replace = false) }
    }

    override fun cancel(jobId: String) {
        lanes.submit(jobId) { armer.cancelJob(jobId) }
    }

    override fun runNow(jobId: String) {
        requireRegistered(jobId)
        lanes.submit(jobId) { armer.runJobNow(jobId) }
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
     * Arms the successor of the generation that just ran.
     *
     * The worker calls it before the work itself, so the chain of a schedule is armed even
     * if the job crashes. The call comes from the backend's own coroutine, so it takes the
     * chain lock of the job id — the same lock the port's commands take.
     */
    internal suspend fun armSuccessor(
        jobId: String,
        payload: JobSchedulePayload,
    ) {
        armer.armSuccessor(jobId, payload)
    }

    /**
     * Waits until every command of [jobId] that was queued before this call has run.
     *
     * The seam a test observes the ordering through: the port's methods are not suspending,
     * so a test that wants to see the effect of a call has to be able to wait for it.
     */
    internal suspend fun awaitIdle(jobId: String) = lanes.awaitIdle(jobId)

    /**
     * How many job ids currently hold a serialization state.
     *
     * A lane that ran out of commands is dropped, so a job id that is never used again does
     * not keep an entry alive for the lifetime of the process. The number is a resource
     * measure, not a behaviour: it exists for the test that watches the lanes go away.
     */
    internal fun activeLaneCount(): Int = lanes.activeLaneCount()

    /**
     * Every registration the backend holds for [jobId], whatever state it is in.
     *
     * The seam a test observes the scheduler through: it asks the backend itself, so a
     * test sees what the backend holds rather than what the adapter believes it holds.
     * A registration that was cancelled is still there — the backend keeps its metadata
     * — so a test can tell "cancelled" from "never armed".
     */
    internal suspend fun registrationsOf(jobId: String): List<QueriedTask> {
        val backend = runtime.get() ?: return emptyList()
        val query = BackendTaskQuery(workerKeys = setOf(jobId))
        return when (val result = backend.operations.queryTasks(query)) {
            is BackendResult.Success -> {
                result.value
            }

            is BackendResult.Rejected -> {
                runtime.logger.e { "the scheduler refused the query for $jobId: ${result.reason}" }
                emptyList()
            }

            is BackendResult.Unsupported -> {
                runtime.logger.e { "the scheduler does not support querying" }
                emptyList()
            }

            is BackendResult.Failure -> {
                runtime.logger.e(result.cause) { "the query for $jobId failed" }
                emptyList()
            }
        }
    }

    /**
     * Closes the scheduler runtime. The application database is *not* closed: the backend
     * never closes a database it was given, and the application owns that lifecycle.
     *
     * Closing releases the backend's ownership lease on the database, which is what
     * lets another process take the scheduler over immediately instead of waiting for the
     * lease to expire. It is therefore part of the production shutdown, not only of the
     * tests.
     *
     * The close is idempotent and survives a cancelled scope: the runtime's own close
     * releases the lease, and a scheduler that cannot release it would leave the
     * database owned by a process that is gone.
     */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            runtime.close()
        }
    }
}

/**
 * The application's clock, as the [java.time.Clock] the JVM backend reads.
 *
 * The backend derives the deadline of a schedule from this clock, so it has to be the
 * *same* clock the rest of the adapter uses: a second, independent time source would
 * let the schedule and the boundary disagree.
 */
internal class JavaClockAdapter(private val clock: Clock) : java.time.Clock() {
    override fun getZone(): ZoneId = ZoneId.systemDefault()

    override fun withZone(zone: ZoneId): java.time.Clock = this

    override fun instant(): java.time.Instant = java.time.Instant.ofEpochMilli(clock.now().toEpochMilliseconds())
}

/**
 * The library's log levels, on the application's own logger.
 *
 * The library logs through its own port; the application logs through Kermit. The mapping is
 * the whole of the translation — the tag and the message are passed on, the level decides
 * which Kermit call carries them.
 */
internal fun backendLogger(logger: Logger): BackendLogger =
    BackendLogger { level, tag, message, cause ->
        val text = "$tag: $message"
        when (level) {
            dev.brewkits.kmpworkmanager.utils.Logger.Level.ERROR -> logger.e(cause) { text }

            dev.brewkits.kmpworkmanager.utils.Logger.Level.WARN -> logger.w(cause) { text }

            dev.brewkits.kmpworkmanager.utils.Logger.Level.INFO -> logger.i { text }

            dev.brewkits.kmpworkmanager.utils.Logger.Level.DEBUG_LEVEL,
            dev.brewkits.kmpworkmanager.utils.Logger.Level.VERBOSE,
            -> logger.d { text }
        }
    }
