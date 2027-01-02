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
import dev.brewkits.kmpworkmanager.background.domain.kind
import dev.brewkits.kmpworkmanager.jvm.durable.DurableBackendConfig
import dev.brewkits.kmpworkmanager.jvm.durable.DurableJvmBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration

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
 * The id of a registration names the generation it belongs to: `bg-<job>@<schedule
 * tag>@<generation>@<due of the registration that armed it>`. The successor of a
 * generation is therefore always the same registration, whatever the attempt count is — a
 * retry arms the same successor under the same id, and the *keep* policy leaves the armed
 * timer alone instead of adding a second one. The due of the registration that armed it
 * is fixed in its payload, which is what makes the successor's id stable across attempts.
 *
 * ## How a replacement survives a crash
 *
 * Replacing a schedule is two operations: arming the new chain and cancelling the old one.
 * They cannot be one atomic operation — the backend has no transaction that spans them —
 * and a process that dies between them leaves *both* chains armed. The adapter must not
 * answer that state with a guess, so the chains are told apart by a **generation** that is
 * part of the registration's own id: the current chain of a job is the chain with the
 * highest generation, and a chain that is not the current one may not arm a successor —
 * whatever any process remembers about the schedule.
 *
 * The order is the other half of it: the new chain is armed **first** and the old one is
 * cancelled afterwards. A crash in between leaves a stale chain behind, which the next
 * start cancels — the opposite order would leave the job with no schedule at all.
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
 *   request that arrives while the work is running is satisfied by that work, exactly as
 *   the port promises.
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
 * - *which chain of a job is the current one* — the generation, which is durable. The tag
 *   above is a per-process veto; the generation is the answer that survives a restart, and
 *   it is the one a successor is checked against.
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
 * The lock is also what makes a cancellation final. The backend does not *confirm* the
 * cancellation of a running work item — it answers `WORK_ITEM_CURRENTLY_EXECUTING` —
 * so the adapter does not leave the running work to that answer: the worker registers
 * the coroutine it runs in, and a cancellation of the job cancels the coroutines that
 * are registered for it. What the work item ends as is the adapter's own doing too: a
 * cancelled work item is a success, not a failure, so it is neither retried nor
 * replayed.
 *
 * A cancelled job is *disarmed* as well, so the generation that is running finds that
 * the job is armed with nothing: it does not arm a successor, and — the same check —
 * it does not do the work either.
 *
 * ## The check that comes before the work
 *
 * A generation that was replaced must not only fail to arm a successor; it must not do
 * the work either. The side effect of a replaced schedule — a sync pushed to the server
 * under a schedule the user has already changed — is the thing a replacement is meant to
 * prevent, and a check that only guards the *next* generation leaves it in place.
 *
 * So the worker asks the adapter before it does anything: the same check that decides
 * whether a chain may arm its successor decides whether it may run, and the two answers
 * are one answer — the registration is the current chain of its job, or it is not. The
 * check, the arming of the successor and the registration of the running worker all
 * happen under the lock, so a cancellation cannot slip between the check and the work:
 * it either finds the worker registered and cancels it, or it disarms the job and the
 * worker never starts.
 *
 * An immediate run is not a chain and is not fenced by the generation: it runs once,
 * arms nothing, and is governed by the cancellation alone.
 */
@Suppress("TooManyFunctions") // 29 functions: one per decision the adapter makes about the armed chain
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

    /**
     * The answers the backend is made to give about an arming.
     *
     * The published backend cannot be told to fail an arming: `DurableJvmBackend` does
     * not expose the engine's hooks, and the deadline the adapter computes is always in
     * the future, so the backend never refuses it. The seam is therefore the only way to
     * bring about the state the fix is about — a backend that answers an arming with a
     * failure — and it answers the registrations a test names, one at a time.
     *
     * Everything else in such a test is the real backend, in the real database.
     */
    internal val armAnswers = ArmAnswers()

    /**
     * The coroutines of the workers that are running right now, per job.
     *
     * The backend does not *confirm* the cancellation of a running work item — it
     * answers `WORK_ITEM_CURRENTLY_EXECUTING` — so the adapter does not leave the
     * running work to that answer: the worker registers its coroutine here before it
     * does the work, and a cancellation of the job cancels the coroutines that are
     * registered for it.
     *
     * The map is read and written under [chainLock] only. That is what makes the two
     * races decidable: a worker that registered before the cancellation is cancelled by
     * it, and a worker that registers after it finds the job disarmed and does not run
     * at all.
     */
    private val runningWorkers = mutableMapOf<String, MutableSet<RunningWorker>>()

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
     * Arms a new chain of [jobId] and leaves the chain it replaces armed.
     *
     * This is the window a crash leaves behind: the new chain is armed, the old one is
     * still there, and the process that knows about the replacement is gone. There is no
     * other way to make a process die in the middle of a replacement, so this seam is how a
     * test brings that state about — against the real backend, in the real database.
     *
     * It deliberately does not remember the new schedule: a process that comes back after
     * a crash remembers nothing, and that is exactly the state the recovery has to survive.
     */
    internal suspend fun armChainWithoutCancelling(
        jobId: String,
        schedule: JobSchedule,
    ): Boolean =
        chainLock.withLock {
            val rows =
                when (val query = queryRegistrations(jobId)) {
                    is RegistrationQuery.Rows -> {
                        query.rows
                    }

                    is RegistrationQuery.Failed -> {
                        reportQueryFailure(logger, crashReporter, jobId, query)
                        return@withLock false
                    }

                    is RegistrationQuery.Unavailable -> {
                        return@withLock false
                    }
                }
            val generation = currentGeneration(plan, jobId, rows) + 1
            arm(
                jobId,
                schedule,
                plan.firstDue(schedule),
                generation,
                parentDue = null,
                policy = ExistingPolicy.KEEP,
            ) is ArmOutcome.Armed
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
        when (val query = queryRegistrations(jobId)) {
            is RegistrationQuery.Failed -> {
                reportQueryFailure(logger, crashReporter, jobId, query)
                return@withLock
            }

            is RegistrationQuery.Unavailable -> {
                logger.e { "$jobId: the registrations are unknown (${query.reason}); the schedule was left alone" }
                return@withLock
            }

            is RegistrationQuery.Rows -> {
                val rows = query.rows
                // The current chain of the job is the one with the highest generation —
                // durably, in the ids the backend answers with, not in the memory of this
                // process. A chain that a newer one replaced is stale even if this process
                // never heard of the replacement.
                val current = currentGeneration(plan, jobId, rows)
                val live = liveChain(plan, jobId, rows, current)

                // A stale chain is not allowed to stay armed, whatever this process
                // remembers about it. This is what a crash between the arming of a new
                // chain and the cancellation of the old one leaves behind.
                cancelStaleChains(jobId, rows, current)

                if (replace) {
                    // The schedule is armed already: the deadline it carries is kept, so a
                    // repeated call does not move it.
                    if (live.any { plan.tagOfRegistration(jobId, it.id) == tag }) {
                        logger.d { "$jobId: the schedule is armed already; keeping it" }
                        plan.rememberTag(jobId, tag)
                        return@withLock
                    }
                } else if (live.isNotEmpty()) {
                    // A re-arm asks about the job as a whole: the chain is armed or it is
                    // not, whatever schedule it carries, and a second chain of the same
                    // job is never what the caller wanted.
                    logger.d { "$jobId: the chain is armed already; keeping it" }
                    return@withLock
                }

                // A new chain. Its generation is one above the newest one the job ever
                // had, so the chain this one replaces is stale the moment it is armed.
                val generation = current + 1
                val armed =
                    arm(
                        jobId,
                        schedule,
                        plan.firstDue(schedule),
                        generation,
                        parentDue = null,
                        policy = ExistingPolicy.KEEP,
                    )
                if (armed !is ArmOutcome.Armed) {
                    // The arming failed, so the schedule was not replaced: the chain that is
                    // armed stays armed, and the failure is reported. A replacement that
                    // failed halfway is not a replacement.
                    return@withLock
                }
                plan.rememberTag(jobId, tag)
                // The generation that is running right now is stopped: the work it is
                // doing belongs to the schedule the user has just replaced, and the side
                // effect of a replaced schedule is the thing a replacement exists to
                // prevent. The backend does not confirm the cancellation of a running
                // work item — it answers `WORK_ITEM_CURRENTLY_EXECUTING` — so the
                // adapter stops it here.
                cancelRunningWorkers(jobId, generation)
                // The chain this one replaces is cancelled *after* the new chain is armed:
                // a crash in between leaves a stale chain behind, which the next start
                // cancels — the other order would leave the job with no schedule at all.
                //
                // The registrations are asked for again, because the generation that was
                // running when the replacement arrived may have armed its own successor
                // in the meantime — and that successor belongs to the chain that is
                // replaced, so it has to go with it. The rows of the first query cannot
                // know about it: it was armed after that query.
                when (val after = queryRegistrations(jobId)) {
                    is RegistrationQuery.Rows -> cancelStaleChains(jobId, after.rows, generation)
                    is RegistrationQuery.Failed -> reportQueryFailure(logger, crashReporter, jobId, after)
                    is RegistrationQuery.Unavailable -> Unit
                }
            }
        }
    }

    /**
     * Cancels the chains of [jobId] that are not the current one.
     *
     * A registration is stale when its chain is older than [currentGeneration] — or when it
     * carries no generation at all, which is a registration of a build that predates the
     * generation and can therefore not prove that it is the current chain.
     *
     * The registrations that are kept are the ones of the current chain and the immediate
     * run. An immediate run is not a chain — it is one registration that runs the job once —
     * so a schedule that arrives after it must not throw it away.
     *
     * A cancellation that the backend refuses is reported rather than swallowed: a
     * replacement that could not cancel what it replaced is not a completed replacement.
     *
     * A registration that is *running* is the one exception: the backend does not stop a
     * running work item, and it says so. That is not a failed replacement — the running
     * generation cannot arm a successor any more, because its generation is no longer the
     * newest one of the job, and that answer does not depend on the memory of any process.
     */
    private suspend fun cancelStaleChains(
        jobId: String,
        rows: List<QueriedTask>,
        currentGeneration: Long,
    ) {
        rows
            .asSequence()
            .filter { isArmed(it) }
            .filter { isChainRegistration(plan, jobId, it.id) }
            .filter { row ->
                val generation = plan.generationOfRegistration(jobId, row.id)
                generation == null || generation < currentGeneration
            }.forEach { row -> cancelRow(row.id) }
    }

    /**
     * Cancels the chains that a newer chain of the same job has replaced.
     *
     * This is the recovery of a process that died between arming a new chain and cancelling
     * the old one: the two chains are both armed, and only the newer one may continue. The
     * recovery runs when the backend is opened — once per process — so that it does not
     * depend on the application asking for a schedule: a job whose schedule nobody asks
     * for any more must not keep a stale chain running either.
     */
    private suspend fun recoverStaleChains(runtime: BackendRuntime) {
        catalog.all().forEach { job ->
            when (val query = allRegistrations(runtime, job.id)) {
                is RegistrationQuery.Rows -> {
                    val current = currentGeneration(plan, job.id, query.rows)
                    cancelStaleChains(job.id, query.rows, current)
                }

                is RegistrationQuery.Failed -> {
                    reportQueryFailure(logger, crashReporter, job.id, query)
                }

                is RegistrationQuery.Unavailable -> {
                    Unit
                }
            }
        }
    }

    private suspend fun cancelJob(jobId: String) {
        chainLock.withLock {
            // The job is disarmed whatever the backend says. A cancelled job must not
            // arm a successor, and it must not do the work either: the successor is
            // armed by the worker that may be running right now, and that worker does
            // the work before it arms anything.
            plan.disarm(jobId)
            // The backend does not *confirm* the cancellation of a running work item —
            // it answers `WORK_ITEM_CURRENTLY_EXECUTING` — so the adapter does not leave
            // the running work to that answer: the coroutines of the workers that are
            // running right now are cancelled, and the cancellation reaches the work
            // itself.
            //
            // The workers are registered under this same lock, so there is no window
            // between the check and the arming of the work: a worker that registered
            // before this call is cancelled by it, and a worker that registers after it
            // finds the job disarmed and does not run at all.
            cancelRunningWorkers(jobId)
            val runtime = runtime() ?: return@withLock
            when (val result = runtime.operations.cancelByWorkerKey(jobId)) {
                is BackendResult.Success -> {
                    logger.d { "$jobId: cancelled" }
                }

                is BackendResult.Rejected -> {
                    if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                        // The work is running; the backend does not stop it. The adapter
                        // has stopped it — the coroutine of the worker was cancelled
                        // above — and the job is disarmed anyway, so the chain does not
                        // come back.
                        logger.w { "$jobId: a registration of it was running; the work was cancelled by the adapter" }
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
        // A request that comes after a cancellation is a new request, and it must not
        // be swallowed by the registration the cancellation is about.
        //
        // The backend does not cancel a registration that is running: it answers
        // `WORK_ITEM_CURRENTLY_EXECUTING`, and the adapter stops the work itself. The
        // backend deletes that registration when the worker answers, and until it does
        // the registration still holds the id of the immediate run — and the *keep*
        // policy keeps the registration that is there, so a request that arrives in
        // that window is coalesced into a registration that is dying and is lost.
        //
        // So the cancellation waits for the registration it cancelled to be over. The
        // wait is bounded, and a backend that cannot answer ends it: an unknown state
        // is not a state to wait for.
        awaitTheSettledImmediateRun(jobId)
    }

    /**
     * Waits until the registration of the immediate run of [jobId] is over.
     *
     * A registration is over when it is not armed any more: the backend deletes the row
     * of a work item that is done, and the id it held is free for the next request.
     */
    private suspend fun awaitTheSettledImmediateRun(jobId: String) {
        val runtime = runtime() ?: return
        val id = plan.registrationId(jobId, plan.tagOf(JobSchedule.OnDemand), IMMEDIATE_GENERATION, null)
        withTimeoutOrNull(SETTLE_TIMEOUT) {
            while (true) {
                val row =
                    when (val query = allRegistrations(runtime, jobId)) {
                        is RegistrationQuery.Rows -> query.rows.firstOrNull { it.id == id }

                        // The state is unknown: there is nothing to wait for, and the
                        // wait must not become a hang.
                        is RegistrationQuery.Failed -> return@withTimeoutOrNull

                        is RegistrationQuery.Unavailable -> return@withTimeoutOrNull
                    }
                if (row == null || !isArmed(row)) return@withTimeoutOrNull
                delay(SETTLE_POLL_MILLIS)
            }
        }
    }

    /**
     * Runs the job now, without touching its schedule.
     *
     * The immediate run is a registration of its own, so the periodic chain of the same job
     * keeps its own timer. The *one follow-up* policy is what keeps two immediate requests
     * from becoming two executions — but the *keep* policy is the one that keeps the
     * promise of the port: a request that arrives while the work is running is satisfied
     * by that work, and a request that arrives while it is still pending is coalesced
     * into it. The keep policy is what the port promises, and the library's follow-up
     * policy is not: it keeps a second execution for a request that came while the first
     * one was running, which is a second run the caller did not ask for.
     *
     * The registration of an immediate run always carries the same id, so the requests
     * of a job are one registration: the work of the job runs once, however many times
     * the caller asked for it while it was running.
     */
    private suspend fun runJobNow(jobId: String) =
        chainLock.withLock {
            arm(
                jobId,
                JobSchedule.OnDemand,
                plan.nowMillis(),
                generation = 0,
                parentDue = null,
                policy = ExistingPolicy.KEEP,
                // The immediate run carries the count of the cancellations of the job it
                // was armed at: a cancellation that comes after this point reaches it,
                // and a cancellation that came before it does not — an explicit request
                // that follows a cancellation is a new request and runs.
                payloadGeneration = plan.cancelEpoch(jobId),
            )
        }

    /**
     * Registers one generation of a schedule.
     *
     * [parentDue] names the generation that armed this one and is part of the registration's
     * id: it is what makes the id of a successor stable across the attempts of its parent.
     *
     * What came of it: a caller that replaces a schedule has to know it, because a
     * registration that did not happen is not a replacement and must not be followed by the
     * cancellation of the chain that is still armed. A caller that arms a *successor*
     * has to know it too, because the work of the generation that fired may only run
     * after its successor is armed — otherwise the chain ends with the work, silently.
     */
    private suspend fun arm(
        jobId: String,
        schedule: JobSchedule,
        due: Long,
        generation: Long,
        parentDue: Long?,
        policy: ExistingPolicy,
        payloadGeneration: Long = generation,
    ): ArmOutcome {
        // No backend means no registration. The reason was already reported when the
        // backend refused to start, so this is not a second report of the same fact — but
        // the answer is a failure and not a success: the schedule is not armed.
        val runtime = runtime() ?: return ArmOutcome.Transient("the backend is not available")
        val tag = plan.tagOf(schedule)
        val id = plan.registrationId(jobId, tag, generation, parentDue)
        // The answers a test brings about: the published backend cannot be told to fail an
        // arming, and the state the fix is about is a backend that answers with a failure.
        armAnswers.take(id)?.let { answer ->
            reportArmFailure(logger, crashReporter, jobId, id, answer)
            return answer
        }
        val request =
            BackendTaskRequest(
                id = id,
                trigger = TaskTrigger.Exact(due),
                workerKey = jobId,
                inputJson =
                    JobSchedulePayloadCodec.encode(JobSchedulePayload(schedule, due, payloadGeneration)),
                // No network constraint: the backend refuses one, and the job's own failure
                // is what a missing network looks like.
                // The registration carries no budget of its own: the backend of v4.2.1
                // reads the budget of the registration when a failure does not name an
                // attempt cap, and that is the only way to say "this work item ends
                // here". A failure that may pass names its own cap
                // (`WorkerResult.Retry(attemptCap = MAX_ATTEMPTS)`), and the backend
                // prefers that cap over the budget — so the attempts of a retryable
                // failure do not change.
                //
                // The cost is named in the ADR: an execution that was interrupted by the
                // death of the process is not replayed, because the recovery of an
                // expired claim asks the same budget. A chain survives it — its
                // successor is armed before the work runs — and the job re-arms what
                // it must not miss when it starts.
                constraints = Constraints(backoffDelayMs = RETRY_DELAY_MS, maxRetries = NO_IMPLICIT_RETRIES),
                tags = setOf(tag),
                policy = policy,
            )
        val outcome =
            when (val result = runtime.operations.enqueue(request)) {
                is BackendResult.Success -> {
                    logger.d { "$jobId: armed $id for $due" }
                    ArmOutcome.Armed
                }

                is BackendResult.Rejected -> {
                    ArmOutcome.of(
                        result.reason.isTransient(),
                        "the scheduler refused '$id': ${result.reason} ${result.message.orEmpty()}",
                    )
                }

                is BackendResult.Unsupported -> {
                    ArmOutcome.of(false, "the scheduler does not support ${result.capability}")
                }

                is BackendResult.Failure -> {
                    ArmOutcome.of(result.retryable, "arming $id failed", result.cause)
                }
            }
        if (outcome !is ArmOutcome.Armed) {
            reportArmFailure(logger, crashReporter, jobId, id, outcome)
        }
        return outcome
    }

    /**
     * The verdict on the registration the worker is about to run, taken before the work.
     *
     * The worker asks here for two reasons. The first is the side effect: a registration
     * that was replaced must not push anything to the server under a schedule the user has
     * already changed — and the check that decides whether a chain may arm its successor
     * is the same check, so the two answers cannot drift apart. The second is the
     * cancellation: the worker is registered as running under the same lock, so a
     * cancellation either finds the worker here and cancels it, or it disarms the job and
     * the worker never starts.
     *
     * An immediate run is not a chain: it is not fenced by the generation, and it arms
     * nothing. It is registered as running all the same — a cancellation reaches it like
     * it reaches any other work.
     */
    private suspend fun beginExecution(
        jobId: String,
        payload: JobSchedulePayload,
        worker: Job,
    ): ExecutionVerdict =
        chainLock.withLock {
            if (payload.schedule is JobSchedule.OnDemand) {
                // An immediate run is not a chain: it is never replaced by a schedule, and
                // it carries no generation of its own. What says that it is stale is the
                // count of the cancellations of the job: a count that is larger than the one
                // the run was armed with means the user cancelled in between, and this run
                // is work the user cancelled.
                if (plan.cancelEpoch(jobId) > payload.generation) {
                    logger.d { "$jobId: the immediate run was armed before the cancellation; it does not run" }
                    return@withLock ExecutionVerdict.Replaced
                }
                // An immediate run is no chain: it carries no chain generation, so a
                // replacement does not stop it — only a cancellation does.
                registerRunning(jobId, worker, chainGeneration = null)
                return@withLock ExecutionVerdict.Current
            }
            when (val fence = fence(jobId, payload)) {
                is ExecutionVerdict.Replaced -> return@withLock fence
                is ExecutionVerdict.Unknown -> return@withLock fence
                is ExecutionVerdict.ArmFailed -> return@withLock fence
                ExecutionVerdict.Current -> Unit
            }
            // The chain is the current one: it arms its successor before the work runs —
            // and the work runs only if that succeeded. A successor that could not be
            // armed means a chain that ends with this work, and nothing would say so.
            val armed = armSuccessorLocked(jobId, payload)
            if (armed !is ArmOutcome.Armed) {
                return@withLock ExecutionVerdict.ArmFailed(
                    armed.reason,
                    permanent = armed is ArmOutcome.Permanent,
                )
            }
            registerRunning(jobId, worker, payload.generation)
            ExecutionVerdict.Current
        }

    /**
     * The worker is done: the registration of [worker] is dropped.
     *
     * The worker calls this from its `finally`, in a context that cannot be cancelled —
     * a cancelled worker must still give its registration back, or the job would keep a
     * coroutine that is already dead.
     */
    private suspend fun endExecution(
        jobId: String,
        worker: Job,
    ) {
        chainLock.withLock { unregisterRunning(jobId, worker) }
    }

    /** Registers the coroutine of a worker that is about to do the work. */
    private fun registerRunning(
        jobId: String,
        worker: Job,
        chainGeneration: Long?,
    ) {
        runningWorkers.getOrPut(jobId) { mutableSetOf() }.add(RunningWorker(worker, chainGeneration))
    }

    /** Drops the registration of a worker that is done. */
    private fun unregisterRunning(
        jobId: String,
        worker: Job,
    ) {
        val workers = runningWorkers[jobId] ?: return
        workers.removeAll { it.job == worker }
        if (workers.isEmpty()) runningWorkers.remove(jobId)
    }

    /**
     * Stops the workers of [jobId] that are running right now.
     *
     * The backend does not *confirm* the cancellation of a running work item — it
     * answers `WORK_ITEM_CURRENTLY_EXECUTING` — so the adapter does not leave the
     * running work to that answer: the worker runs the job in a coroutine of its own, and
     * cancelling that coroutine is what reaches the work. The job's own `run` sees the
     * cancellation and stops.
     *
     * [generation] narrows the stop to the workers of the chains that are older than it:
     * a replacement stops the generation it replaces, and an immediate run — which is no
     * chain and carries no generation — is never stopped by a replacement.
     */
    private fun cancelRunningWorkers(
        jobId: String,
        generation: Long? = null,
    ) {
        runningWorkers[jobId]
            ?.filter { generation == null || (it.chainGeneration != null && it.chainGeneration < generation) }
            ?.forEach { worker ->
                worker.job.cancel(WorkCancelledByApplication(jobId))
            }
    }

    /**
     * Whether the registration of the job is the current one — the whole of the fence.
     *
     * The check has two halves, and both of them are needed. The first is this process's own
     * memory of the schedule: a job the user cancelled, or a schedule this process replaced,
     * is remembered here and the old chain is refused. The second is the durable one: a
     * chain may only continue itself while it is still the newest chain of its job. A
     * process that died between arming a new chain and cancelling the old one comes back
     * with no memory of either — and the old chain, which is still armed, must not run
     * either. The generation in the registration's own id is what answers that, and it
     * answers it the same way in every process.
     *
     * A backend that cannot be asked is not a backend that has nothing: the answer is
     * [ExecutionVerdict.Unknown], and the work waits for an answer that comes.
     */
    private suspend fun fence(
        jobId: String,
        payload: JobSchedulePayload,
    ): ExecutionVerdict {
        val tag = plan.tagOf(payload.schedule)
        if (!plan.isCurrentTag(jobId, tag)) {
            logger.d { "$jobId: the schedule changed while the job waited; the old chain does not run" }
            return ExecutionVerdict.Replaced
        }
        val generation = payload.generation
        if (generation < FIRST_GENERATION) {
            // A registration that carries no generation cannot prove that its chain is the
            // current one, and a chain that cannot prove it may neither continue itself nor
            // do the work.
            logger.d { "$jobId: the registration carries no generation; the chain does not run" }
            return ExecutionVerdict.Replaced
        }
        val runtime = runtime() ?: return ExecutionVerdict.Unknown("the backend is not available")
        return when (val query = allRegistrations(runtime, jobId)) {
            is RegistrationQuery.Failed -> {
                reportQueryFailure(logger, crashReporter, jobId, query)
                ExecutionVerdict.Unknown(query.reason)
            }

            is RegistrationQuery.Unavailable -> {
                logger.e { "$jobId: the registrations are unknown (${query.reason}); the chain does not run" }
                ExecutionVerdict.Unknown(query.reason)
            }

            is RegistrationQuery.Rows -> {
                val current = currentGeneration(plan, jobId, query.rows)
                if (generation < current) {
                    logger.d {
                        "$jobId: the chain of generation $generation was replaced by generation $current; it does not run"
                    }
                    ExecutionVerdict.Replaced
                } else {
                    ExecutionVerdict.Current
                }
            }
        }
    }

    /**
     * Arms the successor of the generation that just fired.
     *
     * The successor is armed *before* the work runs, so the schedule survives a crash and
     * a terminal failure. A generation whose schedule is no longer the job's current one
     * does not arm anything: the schedule was replaced while the job ran, and the old
     * chain must not come back.
     *
     * The check and the arming happen under [chainLock], and the worker runs on the
     * backend's own coroutine: without the lock, a replacement that arrived between the
     * check and the arming would leave the old chain armed next to the new one.
     */
    internal suspend fun armSuccessor(
        jobId: String,
        payload: JobSchedulePayload,
    ): ArmOutcome? =
        chainLock.withLock {
            if (fence(jobId, payload) !is ExecutionVerdict.Current) {
                return@withLock null
            }
            armSuccessorLocked(jobId, payload)
        }

    /**
     * Arms the successor of a generation that is known to be the current one.
     *
     * The caller holds [chainLock] and has already asked the fence.
     *
     * What came of it: the work of the generation that fired may only run after its
     * successor is armed. A successor that could not be armed means a chain that ends
     * with the work — silently, because nothing failed — so the answer is a failure and
     * not a success.
     */
    private suspend fun armSuccessorLocked(
        jobId: String,
        payload: JobSchedulePayload,
    ): ArmOutcome {
        val boundary =
            payload.boundaryEpochMillis
                ?: return ArmOutcome.Permanent("the registration of the chain carries no boundary")
        val due =
            plan.nextDue(payload.schedule, boundary, plan.nowMillis())
                ?: return ArmOutcome.Permanent("the schedule of the chain has no next occurrence")
        return arm(
            jobId,
            payload.schedule,
            due,
            payload.generation,
            parentDue = boundary,
            policy = ExistingPolicy.KEEP,
        )
    }

    /**
     * Every registration the backend holds for [jobId].
     *
     * The answer is a sealed result rather than a list, because "nothing is registered" and
     * "the backend could not say" are two different states and only one of them is an
     * answer. A caller that cannot tell them apart replaces a chain that is still armed.
     */
    private suspend fun queryRegistrations(jobId: String): RegistrationQuery {
        val runtime = runtime() ?: return RegistrationQuery.Unavailable("the backend is not available")
        return allRegistrations(runtime, jobId)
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
                                gate =
                                    WorkerGate(
                                        begin = { jobId, payload, worker -> beginExecution(jobId, payload, worker) },
                                        end = { jobId, worker -> endExecution(jobId, worker) },
                                    ),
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
            // The chains that a newer chain has replaced are cancelled when the backend is
            // opened: a process that died between arming a new chain and cancelling the old
            // one leaves both of them armed, and only the newer one may continue.
            created?.let { recoverStaleChains(it) }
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
 * The generation of the current chain of [jobId].
 *
 * The current chain is the one with the highest generation among the registrations the
 * job ever had — armed, finished or cancelled. The answer comes out of the ids the
 * backend answers with, so it is the same answer in every process, and a process that
 * died halfway through a replacement still knows which chain is current.
 */
private fun currentGeneration(
    plan: SchedulerPlan,
    jobId: String,
    rows: List<QueriedTask>,
): Long = rows.mapNotNull { plan.generationOfRegistration(jobId, it.id) }.maxOrNull() ?: 0L

/**
 * The registrations of the current chain that are still armed.
 *
 * A registration that is running counts as armed: the chain it belongs to is live, and
 * the successor it is about to arm is part of it.
 */
private fun liveChain(
    plan: SchedulerPlan,
    jobId: String,
    rows: List<QueriedTask>,
    generation: Long,
): List<QueriedTask> =
    rows
        .filter { isArmed(it) }
        .filter { isChainRegistration(plan, jobId, it.id) }
        .filter { plan.generationOfRegistration(jobId, it.id) == generation }

/** Whether the registration is armed: waiting to run, or running right now. */
private fun isArmed(row: QueriedTask): Boolean =
    row.state.kind == TaskState.Kind.ENQUEUED || row.state.kind == TaskState.Kind.RUNNING

/**
 * Whether the registration belongs to a chain, as opposed to being an immediate run.
 *
 * An immediate run is not a chain: it is one registration that runs the job once and is
 * gone. It is never replaced by a schedule and never cancelled by one.
 */
private fun isChainRegistration(
    plan: SchedulerPlan,
    jobId: String,
    id: String,
): Boolean = plan.tagOfRegistration(jobId, id) != plan.onDemandTag

/** Reports a query that failed, so that the unknown state is not a silent one. */
private fun reportQueryFailure(
    logger: Logger,
    crashReporter: CrashReportingPort,
    jobId: String,
    query: RegistrationQuery.Failed,
) {
    logger.e(query.cause) { "$jobId: ${query.reason}; the schedule was left alone" }
    crashReporter.report(query.cause, "background_job.query_failed")
}

/**
 * Reports an arming that did not happen.
 *
 * The report is the same for every kind of failure, because the application has to
 * know that the schedule is not armed — a schedule that is not armed is a schedule
 * that does not run, and the difference between "not yet" and "never" is what the
 * report says.
 */
private fun reportArmFailure(
    logger: Logger,
    crashReporter: CrashReportingPort,
    jobId: String,
    id: String,
    outcome: ArmOutcome,
) {
    val cause = outcome.cause ?: IllegalStateException(outcome.reason)
    logger.e(cause) { "$jobId: $id was not armed: ${outcome.reason}" }
    crashReporter.report(cause, "background_job.arm_failed")
}

/**
 * Every registration the backend holds for [jobId], in every state.
 *
 * The states are not filtered: a registration that ran, that was cancelled or that
 * failed is still part of the answer, because the *generation* of a chain is the highest
 * generation the job ever had — and that is only visible in the registrations that are
 * already over. A chain that was replaced and whose cancellation never happened is
 * found this way, which is the whole point of the generation.
 *
 * The answer is a sealed result rather than a list, because "nothing is registered" and
 * "the backend could not say" are two different states and only one of them is an
 * answer. A caller that cannot tell them apart replaces a chain that is still armed.
 */
private suspend fun allRegistrations(
    runtime: BackendRuntime,
    jobId: String,
): RegistrationQuery {
    val query =
        BackendTaskQuery(
            workerKeys = setOf(jobId),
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

/**
 * A worker that is running right now: the coroutine it runs in and the generation it
 * belongs to.
 *
 * The generation is what tells a replacement from a cancellation apart. A replacement
 * stops the generations that are older than the one it arms; a cancellation stops every
 * generation of the job, and an immediate run — which is no chain and carries no chain
 * generation — is stopped by a cancellation but not by a replacement.
 */
private class RunningWorker(val job: Job, val chainGeneration: Long?)

/**
 * What an arming of a registration came to.
 *
 * The three cases are the three states an arming can end in, and the caller has to
 * treat them differently:
 *
 * - [Armed] — the registration is armed: the work may run.
 * - [Transient] — the backend could not arm it *now*, and may be able to later: a
 *   backend that is not ready, a storage that is momentarily unavailable, a quota.
 *   The attempt is worth repeating.
 * - [Permanent] — the backend will not arm it: a request it refuses, a capability it
 *   does not have, a registration that carries no boundary. Repeating it would spend
 *   the user's battery to arrive at the same answer.
 *
 * The distinction matters most for the successor of a chain: a chain whose successor
 * could not be armed may not do its work either, because a work that runs without a
 * successor ends the schedule — silently.
 */
internal sealed interface ArmOutcome {
    /** What the backend said. */
    val reason: String

    /** The failure behind the answer, if there was one. */
    val cause: Throwable?

    /** The registration is armed. */
    data object Armed : ArmOutcome {
        override val reason: String = "armed"
        override val cause: Throwable? = null
    }

    /** The answer of a backend that did not arm the registration. */
    companion object {
        /** The answer of a failure that may pass, or of one that will not. */
        fun of(
            transient: Boolean,
            reason: String,
            cause: Throwable? = null,
        ): ArmOutcome =
            if (transient) {
                Transient(reason, cause)
            } else {
                Permanent(reason, cause)
            }
    }

    /** The backend could not arm the registration, and may be able to later. */
    data class Transient(override val reason: String, override val cause: Throwable? = null) : ArmOutcome

    /** The backend will not arm the registration. */
    data class Permanent(override val reason: String, override val cause: Throwable? = null) : ArmOutcome
}

/**
 * The arming failures a test brings about.
 *
 * The answers are given *instead of* the arming of the registrations that match, so
 * that the adapter has to deal with a backend that refuses — which is the state the
 * fix is about, and the state the published backend cannot be brought into on its own.
 */
internal class ArmAnswers {
    /** One answer: what the backend says about the registrations that match. */
    private class Answer(val matches: (String) -> Boolean, val outcome: ArmOutcome, var remaining: Int)

    private val answers = mutableListOf<Answer>()

    /**
     * The backend answers the arming of every registration whose id matches [matches]
     * with [outcome], [times] times over.
     */
    fun answer(
        matches: (String) -> Boolean,
        outcome: ArmOutcome,
        times: Int = 1,
    ) {
        answers += Answer(matches, outcome, times)
    }

    /** The answer the backend gives to the arming of [id], if there is one. */
    fun take(id: String): ArmOutcome? {
        val answer = answers.firstOrNull { it.remaining > 0 && it.matches(id) } ?: return null
        answer.remaining -= 1
        return answer.outcome
    }
}

/**
 * Whether a refusal of the backend is worth another attempt.
 *
 * The refusals that answer a state — the backend is not ready, the storage is not there,
 * the quota is used up — are worth another attempt; the refusals that answer the request
 * itself — it is invalid, the operating system does not allow it — are not.
 */
private fun RejectionReason.isTransient(): Boolean =
    this == RejectionReason.BACKEND_NOT_READY ||
        this == RejectionReason.STORAGE_UNAVAILABLE ||
        this == RejectionReason.QUOTA ||
        this == RejectionReason.DEADLINE_ALREADY_PASSED ||
        this == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING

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
 * The generation of the first chain of a job.
 *
 * The generations count upwards from one, so that a registration which carries no
 * generation at all — an immediate run, or a registration of a build that predates the
 * generation — is never mistaken for a chain.
 */
private const val FIRST_GENERATION: Long = 1

/**
 * The generation of the immediate run: it is not a chain, and it carries none.
 *
 * The generations count upwards from one, so that a registration which carries no
 * generation at all — an immediate run, or a registration of a build that predates the
 * generation — is never mistaken for a chain.
 */
private const val IMMEDIATE_GENERATION: Long = 0

/**
 * How long a cancellation waits for the registration it cancelled to be over.
 *
 * The wait is short: the work was stopped, and the backend answers as soon as the
 * worker did. It is bounded because a work that does not stop must not hold the
 * scheduler — the request that comes after the cancellation is then coalesced into the
 * registration that is still there, which is the lesser evil.
 */
private val SETTLE_TIMEOUT: Duration = Duration.parse("5s")

/** How long the wait between two questions to the backend lasts. */
private const val SETTLE_POLL_MILLIS: Long = 50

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
