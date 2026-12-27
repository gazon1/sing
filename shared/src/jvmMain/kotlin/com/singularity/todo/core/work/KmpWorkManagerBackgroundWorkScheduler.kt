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
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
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
 *
 * ## What the adapter refuses to guess
 *
 * Two questions have to be answered before the adapter changes anything, and both are
 * answered by the backend rather than by the adapter's own memory:
 *
 * - *what is armed right now* — a query. A query that fails is **not** an answer of
 *   "nothing is armed": it is an answer of "unknown". The adapter makes no decision
 *   on an unknown answer — it arms nothing and cancels nothing — and reports the
 *   failure, because a decision made on an unknown state is how two chains end up
 *   running the same job.
 * - *what the current schedule of a job is* — the tag the job is armed with. It is
 *   remembered per process, because only this process can know that a schedule call
 *   replaced the schedule a running job was armed with.
 *
 * ## One chain at a time, even under a race
 *
 * Every path that changes the armed chain — the `schedule` command, the `cancel`
 * command, the immediate run, and the successor the worker arms before it does the
 * work — runs under one lock. The worker runs on the backend's own coroutine, not on
 * the command processor's, so a sequential processor alone would not be enough: the
 * old worker could check the current tag, and the replacement could arrive in
 * between the check and the arming. One lock over the check *and* the arming closes
 * that window.
 *
 * The lock is also what makes a cancellation final. The backend does not stop a running
 * work item, so the generation that is running when the user cancels stays alive until
 * it finishes — and it is that generation that arms the successor. A cancelled job is
 * therefore *disarmed*: the successor finds that the job is armed with nothing, and
 * arms nothing. The chain does not come back, and it does not come back because of a
 * check that could race, but because the check and the arming are one indivisible
 * step.
 */
@Suppress("TooManyFunctions") // 21 functions: one per decision the adapter makes about the armed chain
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
            try {
                for (command in commands) {
                    runCatchingCancellable { handle(command) }
                        .onFailure { failure ->
                            logger.e(failure) { "the scheduler command failed" }
                            crashReporter.report(failure, "background_job.command_failed")
                        }
                }
            } finally {
                // The processor is the only reader of the channel. When it is gone, the
                // channel is closed too, so a command that arrives afterwards is refused
                // instead of being accepted and never handled.
                commands.close()
            }
        }

    /**
     * The lock every change of the armed chain runs under.
     *
     * It is held by the command processor *and* by the worker that arms a successor:
     * the worker runs on the backend's own coroutine, so the processor's ordering says
     * nothing about the two of them. The lock covers the whole decision — the query,
     * the arming, the change of the current tag and the cancellation of the chain that
     * is replaced — so that a replacement and a successor cannot interleave.
     */
    private val chainLock = Mutex()

    /** Whether this scheduler has been closed. Read by the paths that must not act any more. */
    private val closed = AtomicBoolean(false)

    /**
     * The lock that guards the backend runtime.
     *
     * The runtime is created on first use and closed once; both happen from different
     * coroutines — the command processor and whoever closes the scheduler.
     */
    private val runtimeLock = Mutex()
    private var runtimeOrNull: BackendRuntime? = null

    /** The names, the deadlines and the armed state of the schedules. */
    private val plan = SchedulerPlan(clock = clock, zone = zone)

    override fun schedule(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        submit(Command.Schedule(jobId, schedule))
    }

    override fun scheduleNext(
        jobId: String,
        schedule: JobSchedule,
    ) {
        requireRegistered(jobId)
        submit(Command.ScheduleNext(jobId, schedule))
    }

    override fun cancel(jobId: String) {
        submit(Command.Cancel(jobId))
    }

    override fun runNow(jobId: String) {
        requireRegistered(jobId)
        submit(Command.RunNow(jobId))
    }

    /**
     * Hands a command over to the processor, and says so when it cannot be handed over.
     *
     * The port's methods do not suspend and do not return a result, so the only way a
     * caller can learn that its command was not accepted is the report. A command that
     * is accepted silently and never handled is the failure this exists to end: the
     * application would believe the job is scheduled while nothing is armed.
     */
    private fun submit(command: Command) {
        if (closed.get() || !processor.isActive) {
            refuse(command)
            return
        }
        if (commands.trySend(command).isFailure) {
            refuse(command)
        }
    }

    /** Reports a command the scheduler could not accept. */
    private fun refuse(command: Command) {
        logger.e { "the scheduler is closed; the command was not accepted: $command" }
        crashReporter.report(
            IllegalStateException("The background scheduler is closed; the command was not accepted."),
            "background_job.command_rejected",
        )
    }

    /**
     * Closes the scheduler runtime. The application database is *not* closed: the backend
     * never closes a database it was given, and the application owns that lifecycle.
     *
     * Closing releases the backend's ownership lease on the database, which is what
     * lets another process take the scheduler over immediately instead of waiting for
     * the lease to expire. It is therefore part of the production shutdown, not only of
     * the tests.
     *
     * The close is idempotent and survives a cancelled scope: the runtime's own close
     * releases the lease, and a scheduler that cannot release it would leave the
     * database owned by a process that is gone.
     */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            commands.close()
            processor.join()
            val runtime =
                runtimeLock.withLock {
                    runtimeOrNull.also { runtimeOrNull = null }
                }
            runtime?.let {
                runCatchingCancellable { it.close() }
                    .onFailure { failure ->
                        logger.e(failure) { "the background scheduler runtime did not close cleanly" }
                        crashReporter.report(failure, "background_job.close_failed")
                    }
            }
        }
    }

    /** Waits until every command that was queued before this call has been processed. */
    internal suspend fun awaitIdle() {
        val idle = CompletableDeferred<Unit>()
        if (commands.trySend(Command.Idle(idle)).isFailure) return
        select {
            idle.onAwait { }
            processor.onJoin { }
        }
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
        if (closed.get() && command !is Command.Idle) {
            // The scheduler is on its way out and this command was queued before the
            // close. It cannot be carried out any more, and the only honest answer is
            // to say so: the caller believes the work was scheduled.
            refuse(command)
            return
        }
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
     *
     * The whole decision runs under [chainLock], because the worker that arms a successor
     * runs on the backend's own coroutine: a replacement that arrived between that
     * worker's check and its arming would leave two chains behind.
     *
     * A query that failed leaves the schedule exactly as it was. The adapter does not
     * arm on an unknown state and does not cancel on an unknown state — the old chain
     * stays armed, and the failure is reported.
     */
    private suspend fun armSchedule(
        jobId: String,
        schedule: JobSchedule,
        replace: Boolean,
    ) = chainLock.withLock {
        val tag = plan.tagOf(schedule)
        // A replacement asks about *this* schedule — the chain it replaces is the
        // one that carries another tag. A re-arm asks about the job as a whole:
        // the chain is armed or it is not, whatever schedule it carries, and a
        // second chain of the same job is never what the caller wanted.
        when (val query = registrations(jobId, if (replace) tag else null)) {
            is RegistrationQuery.Failed -> {
                reportQueryFailure(jobId, query)
                return@withLock
            }

            is RegistrationQuery.Unavailable -> {
                logger.e { "$jobId: the registrations are unknown (${query.reason}); the schedule was left alone" }
                return@withLock
            }

            is RegistrationQuery.Rows -> {
                if (query.rows.isNotEmpty()) {
                    logger.d { "$jobId: the schedule is armed already; keeping it" }
                    if (replace) plan.rememberTag(jobId, tag)
                    return@withLock
                }
            }
        }
        val id = plan.registrationId(jobId, tag, parentDue = null)
        val armed =
            arm(
                jobId,
                schedule,
                plan.firstDue(schedule),
                parentDue = null,
                policy = ExistingPolicy.KEEP,
            )
        if (!armed) {
            // The arming failed, so the schedule was not replaced: the chain that is
            // armed stays armed, and the failure is reported. A replacement that
            // failed halfway is not a replacement.
            return@withLock
        }
        plan.rememberTag(jobId, tag)
        if (!replace) return@withLock
        cancelReplacedChain(jobId, tag, id)
    }

    /**
     * Cancels the chain that [tag] replaced.
     *
     * The registrations that are cancelled are the ones of the *other* chain: the
     * registration that was just armed, and the immediate run, are kept. An immediate run
     * is not a chain — it is one registration that runs the job once — so a schedule that
     * arrives after it must not throw it away.
     *
     * A cancellation that the backend refuses is reported rather than swallowed: a
     * replacement that could not cancel what it replaced is not a completed replacement.
     *
     * A registration that is *running* is the one exception: the backend does not stop a
     * running work item, and it says so. That is not a failed replacement — the running
     * generation cannot arm a successor any more, because the tag it would arm under is
     * no longer the job's schedule and the check and the arming happen under one lock.
     */
    private suspend fun cancelReplacedChain(
        jobId: String,
        tag: String,
        armedId: String,
    ) {
        when (val query = registrations(jobId)) {
            is RegistrationQuery.Failed -> {
                reportQueryFailure(jobId, query)
                return
            }

            is RegistrationQuery.Unavailable -> {
                logger.e {
                    "$jobId: the registrations are unknown (${query.reason}); the replaced chain was left alone"
                }
                return
            }

            is RegistrationQuery.Rows -> {
                query.rows
                    .filter { it.id != armedId }
                    .filter { plan.tagOfRegistration(jobId, it.id) != tag }
                    .filter { plan.tagOfRegistration(jobId, it.id) != plan.onDemandTag }
                    .forEach { row -> cancelRow(row.id) }
            }
        }
    }

    private suspend fun cancelJob(jobId: String) =
        chainLock.withLock {
            // The job is disarmed whatever the backend says. A cancelled job must not
            // arm a successor, and the successor is armed by the worker that may be
            // running right now — the one registration the backend refuses to cancel.
            plan.disarm(jobId)
            val runtime = runtime() ?: return@withLock
            when (val result = runtime.operations.cancelByWorkerKey(jobId)) {
                is BackendResult.Success -> {
                    logger.d { "$jobId: cancelled" }
                }

                is BackendResult.Rejected -> {
                    if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                        // The work is running; the backend does not stop it, and the job
                        // is disarmed anyway, so the chain does not come back.
                        logger.w { "$jobId: a registration of it is running; the cancellation did not stop it" }
                    } else {
                        logger.e { "$jobId: the scheduler refused the cancellation: ${result.reason}" }
                        crashReporter.report(
                            IllegalStateException(
                                "The scheduler refused the cancellation of '$jobId': ${result.reason}",
                            ),
                            "background_job.cancel_failed",
                        )
                    }
                }

                is BackendResult.Unsupported -> {
                    logger.e { "$jobId: the scheduler does not support cancellation" }
                    crashReporter.report(
                        IllegalStateException("The scheduler does not support cancelling '$jobId'."),
                        "background_job.cancel_failed",
                    )
                }

                is BackendResult.Failure -> {
                    logger.e(result.cause) { "$jobId: the cancellation failed" }
                    crashReporter.report(result.cause, "background_job.cancel_failed")
                }
            }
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
    private suspend fun runJobNow(jobId: String) =
        chainLock.withLock {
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
     *
     * Whether the registration happened: a caller that replaces a schedule has to know it,
     * because a registration that did not happen is not a replacement and must not be
     * followed by the cancellation of the chain that is still armed.
     */
    private suspend fun arm(
        jobId: String,
        schedule: JobSchedule,
        due: Long,
        parentDue: Long?,
        policy: ExistingPolicy,
    ): Boolean {
        // No backend means no registration. The reason was already reported when the
        // backend refused to start, so this is not a second report of the same fact.
        val runtime = runtime() ?: return false
        val tag = plan.tagOf(schedule)
        val id = plan.registrationId(jobId, tag, parentDue)
        val request =
            BackendTaskRequest(
                id = id,
                trigger = TaskTrigger.Exact(due),
                workerKey = jobId,
                inputJson = JobSchedulePayloadCodec.encode(JobSchedulePayload(schedule, due)),
                // No network constraint: the backend refuses one, and the job's own failure
                // is what a missing network looks like.
                constraints = Constraints(backoffDelayMs = RETRY_DELAY_MS, maxRetries = MAX_ATTEMPTS - 1),
                tags = setOf(tag),
                policy = policy,
            )
        return when (val result = runtime.operations.enqueue(request)) {
            is BackendResult.Success -> {
                logger.d { "$jobId: armed $id for $due" }
                true
            }

            is BackendResult.Rejected -> {
                logger.e { "$jobId: the scheduler refused $id: ${result.reason} ${result.message.orEmpty()}" }
                crashReporter.report(
                    IllegalStateException("The scheduler refused '$id': ${result.reason} ${result.message.orEmpty()}"),
                    "background_job.arm_failed",
                )
                false
            }

            is BackendResult.Unsupported -> {
                logger.e { "$jobId: the scheduler does not support ${result.capability}" }
                crashReporter.report(
                    IllegalStateException("The scheduler does not support ${result.capability}."),
                    "background_job.arm_failed",
                )
                false
            }

            is BackendResult.Failure -> {
                logger.e(result.cause) { "$jobId: arming $id failed" }
                crashReporter.report(result.cause, "background_job.arm_failed")
                false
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
     *
     * A cancelled job arms nothing either — and that is the case the backend cannot do for
     * us: it refuses to cancel a running work item, so the running generation is still
     * there when it finishes, and it is this call that would put the chain back. The
     * disarm is what stops it.
     *
     * The check and the arming happen under [chainLock], and the worker runs on the
     * backend's own coroutine: without the lock, a replacement that arrived between the
     * check and the arming would leave the old chain armed next to the new one.
     */
    internal suspend fun armSuccessor(
        jobId: String,
        payload: JobSchedulePayload,
    ) = chainLock.withLock {
        val boundary = payload.boundaryEpochMillis ?: return@withLock
        val tag = plan.tagOf(payload.schedule)
        if (!plan.isCurrentTag(jobId, tag)) {
            logger.d { "$jobId: the schedule changed while the job ran; the old chain does not re-arm" }
            return@withLock
        }
        val due = plan.nextDue(payload.schedule, boundary, plan.nowMillis()) ?: return@withLock
        arm(jobId, payload.schedule, due, parentDue = boundary, policy = ExistingPolicy.KEEP)
    }

    /**
     * The registrations the backend holds for [jobId], optionally only the ones of one
     * schedule tag.
     *
     * The answer is a sealed result rather than a list, because "nothing is registered" and
     * "the backend could not say" are two different states and only one of them is an
     * answer. A caller that cannot tell them apart replaces a chain that is still armed.
     */
    private suspend fun registrations(
        jobId: String,
        tag: String? = null,
    ): RegistrationQuery {
        val runtime = runtime() ?: return RegistrationQuery.Unavailable("the backend is not available")
        val query =
            BackendTaskQuery(
                workerKeys = setOf(jobId),
                tags = tag?.let { setOf(it) }.orEmpty(),
                // A registration that is running is armed too: the chain it belongs to is
                // live, and the successor it is about to arm is part of it.
                states = setOf(TaskState.Kind.ENQUEUED, TaskState.Kind.RUNNING),
            )
        return when (val result = runtime.operations.queryTasks(query)) {
            is BackendResult.Success -> {
                RegistrationQuery.Rows(result.value)
            }

            is BackendResult.Rejected -> {
                RegistrationQuery.Failed(
                    "the scheduler refused the query: ${result.reason}",
                    IllegalStateException("The scheduler refused the query for '$jobId': ${result.reason}"),
                )
            }

            is BackendResult.Unsupported -> {
                RegistrationQuery.Failed(
                    "the scheduler does not support querying",
                    IllegalStateException("The scheduler does not support querying."),
                )
            }

            is BackendResult.Failure -> {
                RegistrationQuery.Failed(
                    "the query failed",
                    result.cause,
                )
            }
        }
    }

    /** Reports a query that failed, so that the unknown state is not a silent one. */
    private fun reportQueryFailure(
        jobId: String,
        query: RegistrationQuery.Failed,
    ) {
        logger.e(query.cause) { "$jobId: ${query.reason}; the schedule was left alone" }
        crashReporter.report(query.cause, "background_job.query_failed")
    }

    /**
     * Cancels one registration.
     *
     * The outcome is a value rather than a report: a registration that is *running* is
     * not a failed cancellation — the backend does not stop running work, and says so
     * — while a refusal or a failure is.
     */
    private suspend fun cancelRow(id: String): CancelOutcome {
        val runtime = runtime() ?: return CancelOutcome.REFUSED
        return when (val result = runtime.operations.cancel(id)) {
            is BackendResult.Success -> {
                logger.d { "cancelled $id" }
                CancelOutcome.CANCELLED
            }

            is BackendResult.Rejected -> {
                if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                    logger.w { "$id is running; it was not cancelled" }
                    CancelOutcome.RUNNING
                } else {
                    logger.e { "the scheduler refused to cancel $id: ${result.reason}" }
                    crashReporter.report(
                        IllegalStateException("The scheduler refused to cancel '$id': ${result.reason}"),
                        "background_job.cancel_failed",
                    )
                    CancelOutcome.REFUSED
                }
            }

            is BackendResult.Unsupported -> {
                logger.e { "the scheduler does not support cancellation" }
                crashReporter.report(
                    IllegalStateException("The scheduler does not support cancelling '$id'."),
                    "background_job.cancel_failed",
                )
                CancelOutcome.REFUSED
            }

            is BackendResult.Failure -> {
                logger.e(result.cause) { "cancelling $id failed" }
                crashReporter.report(result.cause, "background_job.cancel_failed")
                CancelOutcome.REFUSED
            }
        }
    }

    /** What a cancellation of one registration came to. */
    private enum class CancelOutcome {
        /** The registration was cancelled. */
        CANCELLED,

        /** The registration is running; a running work item is not stopped. */
        RUNNING,

        /** The cancellation was refused or failed. */
        REFUSED,
    }

    /**
     * What the backend holds for a job — or why it could not say.
     *
     * The three cases are the three states a query can end in, and the caller has to
     * treat them differently: [Rows] is an answer, [Failed] is a broken answer, and
     * [Unavailable] is no backend at all.
     */
    private sealed interface RegistrationQuery {
        /** The registrations the backend holds. */
        data class Rows(val rows: List<QueriedTask>) : RegistrationQuery

        /** The backend could not be asked. */
        data class Failed(val reason: String, val cause: Throwable) : RegistrationQuery

        /**
         * There is no backend — the ownership was refused, or the runtime is gone.
         *
         * The refusal has already been reported as `background_job.backend_unavailable`,
         * so this case does not report it a second time.
         */
        data class Unavailable(val reason: String) : RegistrationQuery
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
        if (closed.get()) return null
        runtimeOrNull?.let { return it }
        return runtimeLock.withLock {
            if (closed.get()) return@withLock null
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
     * Every registration the backend holds for [jobId], whatever state it is in.
     *
     * The seam a test observes the scheduler through: it asks the backend itself, so a
     * test sees what the backend holds rather than what the adapter believes it holds.
     * A registration that was cancelled is still there — the backend keeps its metadata
     * — so a test can tell "cancelled" from "never armed".
     */
    internal suspend fun registrationsOf(jobId: String): List<QueriedTask> {
        val runtime = runtime() ?: return emptyList()
        val query = BackendTaskQuery(workerKeys = setOf(jobId))
        return when (val result = runtime.operations.queryTasks(query)) {
            is BackendResult.Success -> {
                result.value
            }

            is BackendResult.Rejected -> {
                logger.e { "the scheduler refused the query for $jobId: ${result.reason}" }
                emptyList()
            }

            is BackendResult.Unsupported -> {
                logger.e { "the scheduler does not support querying" }
                emptyList()
            }

            is BackendResult.Failure -> {
                logger.e(result.cause) { "the query for $jobId failed" }
                emptyList()
            }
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
