package com.singularity.todo.core.work

import androidx.room3.RoomDatabase
import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import dev.brewkits.kmpworkmanager.backend.BackendLogger
import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendRuntime
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import java.time.ZoneId
import kotlin.time.Clock

/**
 * The desktop [BackgroundWorkScheduler], backed by the Room-backed KMP WorkManager backend.
 *
 * ## What the backend is
 *
 * The library's durable JVM backend keeps the scheduler state in tables it creates inside the
 * **application's own Room database**. The application owns that database and its lifecycle;
 * the backend owns the scheduler tables, the scheduler transactions and the single-owner
 * lease. Closing the scheduler runtime does not close the database — the backend never
 * closes a database it was given.
 *
 * ## Why every schedule is a chain of one-shot registrations
 *
 * The library can express a repeating schedule natively, and that is not what this adapter
 * uses. A native periodic registration is *one* row that the engine re-arms after every run —
 * and the row is deleted when the work fails for good. A schedule that lives in that one row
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
 * one. The id of the generation that armed it is fixed in its payload, which is what makes
 * the successor's id stable across attempts.
 *
 * ## What the port's methods mean here
 *
 * - [schedule] arms the schedule if it is not armed yet, and keeps the armed timer if it is.
 *   A *different* schedule for the same job replaces the old chain, so a job never runs on
 *   two schedules at once.
 * - [scheduleNext] arms the next generation only if the chain is not armed already — the
 *   worker arms the successor itself, so an external re-arm is a no-op in the normal case.
 * - [cancel] cancels every registration of the job, pending and running.
 * - [runNow] enqueues an immediate execution under its own registration, so the periodic
 *   schedule of the same job is untouched. Two immediate requests collapse into one: the
 *   library keeps exactly one follow-up per registration.
 *
 * ## The network is not a constraint here
 *
 * The backend refuses a network constraint — there is no operating system behind it to ask.
 * The job's own `requiresNetwork` is therefore not mapped onto a constraint: a job that
 * needs the network and cannot reach it fails with that error, and the failure is retried.
 * The application never treats an unknown network state as a connected one; it simply does
 * not claim the network is up.
 */
class KmpWorkManagerBackgroundWorkScheduler(
    private val catalog: BackgroundJobCatalog,
    private val database: RoomDatabase,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val crashReporter: CrashReportingPort,
    private val logger: Logger = Logger.withTag("KmpWorkManagerBackgroundWork"),
    zone: TimeZone = TimeZone.currentSystemDefault(),
) : BackgroundWorkScheduler {
    /** The commands the port's non-suspending methods hand over to the processor. */
    private val commands = Channel<Command>(Channel.UNLIMITED)

    /**
     * The one coroutine that talks to the backend.
     *
     * The port's methods are not suspending, and the backend's operations are. The commands
     * are therefore queued and processed here, in order, by one coroutine — a scheduler that
     * ran its commands on the caller's thread would block the caller on a database write.
     */
    private val processor =
        scope.launch(CoroutineName("bg-kwm")) {
            for (command in commands) {
                runCatchingCancellable { handle(command) }
                    .onFailure { failure ->
                        logger.e(failure) { "the scheduler command failed" }
                        crashReporter.report(failure, "background_job.command_failed")
                    }
            }
        }

    private val runtimeLock = Mutex()
    private var runtimeOrNull: BackendRuntime? = null

    /** The names, the deadlines and the armed state of the schedules. */
    private val plan = SchedulerPlan(clock = clock, zone = zone)

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        commands.trySend(Command.Schedule(jobId, schedule))
    }

    override fun scheduleNext(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        commands.trySend(Command.ScheduleNext(jobId, schedule))
    }

    override fun cancel(jobId: String) {
        commands.trySend(Command.Cancel(jobId))
    }

    override fun runNow(jobId: String) {
        requireRegistered(jobId)
        commands.trySend(Command.RunNow(jobId))
    }

    /**
     * Closes the scheduler runtime. The application database is *not* closed: the backend
     * never closes a database it was given, and the application owns that lifecycle.
     */
    suspend fun close() {
        commands.close()
        processor.join()
        runtimeOrNull?.let { runtime ->
            runtime.close()
            runtimeOrNull = null
        }
    }

    /** Waits until every command that was queued before this call has been processed. */
    internal suspend fun awaitIdle() {
        val idle = CompletableDeferred<Unit>()
        commands.trySend(Command.Idle(idle))
        idle.await()
    }

    /**
     * The commands the port's methods queue.
     *
     * A sealed hierarchy rather than a lambda per method: the processor is the only place
     * that knows what a command *means*, and the cases are the four verbs of the port.
     */
    private sealed interface Command {
        data class Schedule(val jobId: String, val schedule: JobSchedule) : Command

        data class ScheduleNext(val jobId: String, val schedule: JobSchedule) : Command

        data class Cancel(val jobId: String) : Command

        data class RunNow(val jobId: String) : Command

        data class Idle(val signal: CompletableDeferred<Unit>) : Command
    }

    private suspend fun handle(command: Command) {
        when (command) {
            is Command.Schedule -> armSchedule(command.jobId, command.schedule, replace = true)
            is Command.ScheduleNext -> armSchedule(command.jobId, command.schedule, replace = false)
            is Command.Cancel -> cancelJob(command.jobId)
            is Command.RunNow -> runJobNow(command.jobId)
            is Command.Idle -> command.signal.complete(Unit)
        }
    }

    /**
     * Arms [schedule] for [jobId], unless the schedule is armed already.
     *
     * With [replace] the old chain of the job is cancelled when the schedule differs — a job
     * runs on one schedule, not on two. Without it the chain is only completed when nothing is
     * armed, which is what "re-arm after it ran" means here: the worker armed the successor
     * itself, so an external re-arm would add a second one.
     */
    private suspend fun armSchedule(
        jobId: String,
        schedule: JobSchedule,
        replace: Boolean,
    ) {
        val tag = plan.tagOf(schedule)
        if (pendingRows(jobId, tag).isNotEmpty()) {
            logger.d { "$jobId: the schedule is armed already; keeping it" }
            plan.rememberTag(jobId, tag)
            return
        }
        val id = plan.registrationId(jobId, tag, parentDue = null)
        arm(jobId, schedule, plan.firstDue(schedule), parentDue = null, policy = ExistingPolicy.KEEP)
        plan.rememberTag(jobId, tag)
        if (!replace) return
        // A different schedule: the registrations of the old chain are cancelled, so the job
        // does not run twice per period. The registration that was just armed is kept.
        pendingRows(jobId)
            .filter { it.id != id }
            .forEach { row -> cancelRow(row.id) }
    }

    private suspend fun cancelJob(jobId: String) {
        val runtime = runtime() ?: return
        when (val result = runtime.operations.cancelByWorkerKey(jobId)) {
            is BackendResult.Success -> logger.d { "$jobId: cancelled" }
            is BackendResult.Rejected -> logger.e { "$jobId: the scheduler refused the cancellation: ${result.reason}" }
            is BackendResult.Unsupported -> logger.e { "$jobId: the scheduler does not support cancellation" }
            is BackendResult.Failure -> logger.e(result.cause) { "$jobId: the cancellation failed" }
        }
        plan.forgetTag(jobId)
    }

    /**
     * Runs the job now, without touching its schedule.
     *
     * The immediate run is a registration of its own, so the periodic chain of the same job
     * keeps its own timer. The *one follow-up* policy is what keeps two immediate requests
     * from becoming two executions: a request that arrives while the work is running is
     * retained as the single follow-up, and a request that arrives while it is still pending
     * is coalesced into it.
     */
    private suspend fun runJobNow(jobId: String) {
        arm(
            jobId,
            JobSchedule.OnDemand,
            plan.nowMillis(),
            parentDue = null,
            policy = ExistingPolicy.QUEUE_ONE_FOLLOW_UP,
        )
    }

    /**
     * Registers one generation of a schedule.
     *
     * [parentDue] names the generation that armed this one and is part of the registration's
     * id: it is what makes the id of a successor stable across the attempts of its parent.
     */
    private suspend fun arm(
        jobId: String,
        schedule: JobSchedule,
        due: Long,
        parentDue: Long?,
        policy: ExistingPolicy,
    ) {
        val runtime = runtime() ?: return
        val id = plan.registrationId(jobId, plan.tagOf(schedule), parentDue)
        val request =
            BackendTaskRequest(
                id = id,
                trigger = TaskTrigger.Exact(due),
                workerKey = jobId,
                inputJson = JobSchedulePayloadCodec.encode(JobSchedulePayload(schedule, due)),
                // No network constraint: the backend refuses one, and the job's own failure
                // is what a missing network looks like.
                constraints = Constraints(backoffDelayMs = RETRY_DELAY_MS, maxRetries = MAX_ATTEMPTS - 1),
                tags = setOf(plan.tagOf(schedule)),
                policy = policy,
            )
        when (val result = runtime.operations.enqueue(request)) {
            is BackendResult.Success -> {
                logger.d { "$jobId: armed $id for $due" }
            }

            is BackendResult.Rejected -> {
                logger.e { "$jobId: the scheduler refused $id: ${result.reason} ${result.message.orEmpty()}" }
            }

            is BackendResult.Unsupported -> {
                logger.e { "$jobId: the scheduler does not support ${result.capability}" }
            }

            is BackendResult.Failure -> {
                logger.e(result.cause) { "$jobId: arming $id failed" }
                crashReporter.report(result.cause, "background_job.arm_failed")
            }
        }
    }

    /**
     * Arms the successor of the generation that just fired.
     *
     * Called by the worker *before* the work runs, so the schedule survives a crash and a
     * terminal failure. A generation whose schedule is no longer the job's current one does
     * not arm anything: the schedule was replaced while the job ran, and the old chain must
     * not come back.
     */
    internal suspend fun armSuccessor(
        jobId: String,
        payload: JobSchedulePayload,
    ) {
        val boundary = payload.boundaryEpochMillis ?: return
        val tag = plan.tagOf(payload.schedule)
        if (!plan.isCurrentTag(jobId, tag)) {
            logger.d { "$jobId: the schedule changed while the job ran; the old chain does not re-arm" }
            return
        }
        val due = plan.nextDue(payload.schedule, boundary, plan.nowMillis()) ?: return
        arm(jobId, payload.schedule, due, parentDue = boundary, policy = ExistingPolicy.KEEP)
    }

    /** The pending registrations of [jobId], optionally only the ones of one schedule tag. */
    private suspend fun pendingRows(
        jobId: String,
        tag: String? = null,
    ): List<dev.brewkits.kmpworkmanager.background.domain.QueriedTask> {
        val runtime = runtime() ?: return emptyList()
        val query =
            BackendTaskQuery(
                workerKeys = setOf(jobId),
                tags = tag?.let { setOf(it) }.orEmpty(),
                states = setOf(TaskState.Kind.ENQUEUED),
            )
        return when (val result = runtime.operations.queryTasks(query)) {
            is BackendResult.Success -> {
                result.value
            }

            is BackendResult.Rejected -> {
                logger.e { "$jobId: the scheduler refused the query: ${result.reason}" }
                emptyList()
            }

            is BackendResult.Unsupported -> {
                emptyList()
            }

            is BackendResult.Failure -> {
                logger.e(result.cause) { "$jobId: the query failed" }
                emptyList()
            }
        }
    }

    private suspend fun cancelRow(id: String) {
        val runtime = runtime() ?: return
        when (val result = runtime.operations.cancel(id)) {
            is BackendResult.Success -> logger.d { "cancelled $id" }
            is BackendResult.Rejected -> logger.e { "the scheduler refused to cancel $id: ${result.reason}" }
            is BackendResult.Unsupported -> logger.e { "the scheduler does not support cancellation" }
            is BackendResult.Failure -> logger.e(result.cause) { "cancelling $id failed" }
        }
    }

    /**
     * The backend runtime, created on first use.
     *
     * Lazy on purpose: a process that never schedules anything never claims the scheduler
     * ownership of the database. The desktop runs a second process over the same database —
     * the tool server — and that process must be able to start even while the application
     * owns the scheduler. When the ownership is refused, the failure is reported and the
     * scheduler stays without a backend; a later command tries again.
     */
    private suspend fun runtime(): BackendRuntime? {
        runtimeOrNull?.let { return it }
        return runtimeLock.withLock {
            runtimeOrNull?.let { return@withLock it }
            val created =
                runCatchingCancellable {
                    BackendRuntime.create(
                        backend =
                            DurableJvmBackend(
                                database = database,
                                config = DurableBackendConfig(clock = JavaClockAdapter(clock)),
                            ),
                        workerFactory =
                            CatalogWorkerFactory(
                                catalog = catalog,
                                armSuccessor = { id, payload -> armSuccessor(id, payload) },
                                crashReporter = crashReporter,
                                logger = logger,
                            ),
                        logger = backendLogger(logger),
                        scope = scope,
                    )
                }.fold(
                    onSuccess = { it },
                    onFailure = { failure ->
                        logger.e(failure) { "the background scheduler could not start; it stays without a backend" }
                        crashReporter.report(failure, "background_job.backend_unavailable")
                        null
                    },
                )
            runtimeOrNull = created
            created
        }
    }

    /**
     * A job id that the catalogue does not know is a programming error, not a no-op.
     *
     * The same rule the Android adapter applies: an accepted call that resolves to nothing is
     * indistinguishable from success at every layer above it.
     */
    private fun requireRegistered(jobId: String) {
        checkNotNull(catalog.find(jobId)) {
            "No background job with id '$jobId'. Register it in the catalogue before scheduling."
        }
    }
}

/**
 * The library's clock is a [java.time.Clock]; the application owns a [kotlin.time.Clock].
 *
 * The backend only ever reads the current time from it, so the adapter is a one-line
 * translation — and the application keeps its own clock, which is what the tests move.
 */
private class JavaClockAdapter(private val clock: Clock) : java.time.Clock() {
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
private fun backendLogger(logger: Logger): BackendLogger =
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
