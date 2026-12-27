package com.singularity.todo.core.work

import dev.brewkits.kmpworkmanager.backend.BackendResult
import dev.brewkits.kmpworkmanager.backend.BackendTaskQuery
import dev.brewkits.kmpworkmanager.backend.BackendTaskRequest
import dev.brewkits.kmpworkmanager.backend.RejectionReason
import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.background.domain.QueriedTask
import dev.brewkits.kmpworkmanager.background.domain.TaskState
import dev.brewkits.kmpworkmanager.background.domain.TaskTrigger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * The arms of the schedules: what is armed, what is cancelled, and what is left behind.
 *
 * ## Why the arming lives apart from the port
 *
 * The port of the scheduler has four methods and one job: it answers "is this schedule
 * armed?" and it does not answer "which registration carries it?". The answers to the second
 * question are the arms, the queries of the backend and the locks that keep them in order —
 * and they are the bulk of what the scheduler does.
 *
 * They live here so that the port stays a port: the class that implements the interface
 * holds the four methods the interface declares, and the machinery behind them is a
 * collaborator with a name.
 *
 * ## The chain lock
 *
 * The worker that arms a successor runs on the backend's own coroutine, so the order of the
 * lane says nothing about the two of them. One lock per job id covers the whole decision — the
 * query, the arming, the change of the current tag and the cancellation of the chain that is
 * replaced — so that a replacement and a successor cannot interleave.
 *
 * The locks of different job ids are different locks: a slow job never delays another one.
 */
internal class SchedulerArmer(private val runtime: RuntimeHolder, private val plan: SchedulerPlan) {
    /**
     * The lock that guards the armed chain of one job id.
     *
     * The count of the users is kept under the map's own atomic update, so a lock is never
     * dropped while another caller is about to take it.
     */
    private val chainLocks = ConcurrentHashMap<String, ChainLock>()

    /**
     * Runs a block under the lock of the armed chain of [jobId].
     *
     * The lock is taken for the whole decision, not for one call: the query, the arming and
     * the change of the armed tag are one indivisible step, and the worker that arms a
     * successor takes the same lock.
     */
    private suspend fun <T> withChainLock(
        jobId: String,
        block: suspend () -> T,
    ): T {
        val lock = acquireChainLock(jobId)
        try {
            return lock.mutex.withLock { block() }
        } finally {
            releaseChainLock(jobId, lock)
        }
    }

    /** Takes the chain lock of [jobId], counting the user. */
    private fun acquireChainLock(jobId: String): ChainLock =
        requireNotNull(
            chainLocks.compute(jobId) { _, existing ->
                (existing ?: ChainLock()).also { it.users++ }
            },
        ) { "the chain lock of '$jobId' could not be taken" }

    /**
     * Gives the chain lock of [jobId] back, and drops it when nobody holds it any more.
     *
     * The count and the removal happen inside the map's own atomic update, so a lock can
     * never be dropped while another caller is about to take it.
     */
    private fun releaseChainLock(
        jobId: String,
        lock: ChainLock,
    ) {
        chainLocks.compute(jobId) { _, current ->
            if (current === lock) {
                lock.users--
                if (lock.users == 0) null else current
            } else {
                current
            }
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
     * A query that failed leaves the schedule exactly as it was. The adapter does not
     * arm on an unknown state and does not cancel on an unknown state — the old chain
     * stays armed, and the failure is reported.
     */
    suspend fun armSchedule(
        jobId: String,
        schedule: JobSchedule,
        replace: Boolean,
    ) = withChainLock(jobId) {
        val tag = plan.tagOf(schedule)
        // A replacement asks about *this* schedule — the chain it replaces is the
        // one that carries another tag. A re-arm asks about the job as a whole:
        // the chain is armed or it is not, whatever schedule it carries, and a
        // second chain of the same job is never what the caller wanted.
        when (val query = registrations(jobId, if (replace) tag else null)) {
            is RegistrationQuery.Failed -> {
                reportQueryFailure(jobId, query)
                return@withChainLock
            }

            is RegistrationQuery.Unavailable -> {
                runtime.logger.e {
                    "$jobId: the registrations are unknown (${query.reason}); the schedule was left alone"
                }
                return@withChainLock
            }

            is RegistrationQuery.Rows -> {
                if (query.rows.isNotEmpty()) {
                    runtime.logger.d { "$jobId: the schedule is armed already; keeping it" }
                    if (replace) plan.rememberTag(jobId, tag)
                    return@withChainLock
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
            return@withChainLock
        }
        plan.rememberTag(jobId, tag)
        if (!replace) return@withChainLock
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
                runtime.logger.e {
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

    /**
     * Cancels every registration of [jobId].
     *
     * The job is disarmed whatever the backend says. A cancelled job must not arm a
     * successor, and the successor is armed by the worker that may be running right now —
     * the one registration the backend refuses to cancel.
     */
    suspend fun cancelJob(jobId: String) =
        withChainLock(jobId) {
            plan.disarm(jobId)
            val backend = runtime.get() ?: return@withChainLock
            when (val result = backend.operations.cancelByWorkerKey(jobId)) {
                is BackendResult.Success -> {
                    runtime.logger.d { "$jobId: cancelled" }
                }

                is BackendResult.Rejected -> {
                    if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                        // The work is running; the backend does not stop it, and the job
                        // is disarmed anyway, so the chain does not come back.
                        runtime.logger.w { "$jobId: a registration of it is running; the cancellation did not stop it" }
                    } else {
                        runtime.logger.e { "$jobId: the scheduler refused the cancellation: ${result.reason}" }
                        runtime.crashReporter.report(
                            IllegalStateException(
                                "The scheduler refused the cancellation of '$jobId': ${result.reason}",
                            ),
                            "background_job.cancel_failed",
                        )
                    }
                }

                is BackendResult.Unsupported -> {
                    runtime.logger.e { "$jobId: the scheduler does not support cancellation" }
                    runtime.crashReporter.report(
                        IllegalStateException("The scheduler does not support cancelling '$jobId'."),
                        "background_job.cancel_failed",
                    )
                }

                is BackendResult.Failure -> {
                    runtime.logger.e(result.cause) { "$jobId: the cancellation failed" }
                    runtime.crashReporter.report(result.cause, "background_job.cancel_failed")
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
    suspend fun runJobNow(jobId: String) =
        withChainLock(jobId) {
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
        val backend = runtime.get() ?: return false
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
        return when (val result = backend.operations.enqueue(request)) {
            is BackendResult.Success -> {
                runtime.logger.d { "$jobId: armed $id for $due" }
                true
            }

            is BackendResult.Rejected -> {
                runtime.logger.e { "$jobId: the scheduler refused $id: ${result.reason} ${result.message}" }
                runtime.crashReporter.report(
                    IllegalStateException("The scheduler refused '$id': ${result.reason} ${result.message}"),
                    "background_job.arm_failed",
                )
                false
            }

            is BackendResult.Unsupported -> {
                runtime.logger.e { "$jobId: the scheduler does not support ${result.capability}" }
                runtime.crashReporter.report(
                    IllegalStateException("The scheduler does not support ${result.capability}."),
                    "background_job.arm_failed",
                )
                false
            }

            is BackendResult.Failure -> {
                runtime.logger.e(result.cause) { "$jobId: arming $id failed" }
                runtime.crashReporter.report(result.cause, "background_job.arm_failed")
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
     * The check and the arming happen under the chain lock of the job id, and the worker
     * runs on the backend's own coroutine: without the lock, a replacement that arrived
     * between that worker's check and its arming would leave the old chain armed next to
     * the new one.
     */
    suspend fun armSuccessor(
        jobId: String,
        payload: JobSchedulePayload,
    ) = withChainLock(jobId) {
        val boundary = payload.boundaryEpochMillis ?: return@withChainLock
        val tag = plan.tagOf(payload.schedule)
        if (!plan.isCurrentTag(jobId, tag)) {
            runtime.logger.d { "$jobId: the schedule changed while the job ran; the old chain does not re-arm" }
            return@withChainLock
        }
        val due = plan.nextDue(payload.schedule, boundary, plan.nowMillis()) ?: return@withChainLock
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
        val backend = runtime.get() ?: return RegistrationQuery.Unavailable("the backend is not available")
        val query =
            BackendTaskQuery(
                workerKeys = setOf(jobId),
                tags = tag?.let { setOf(it) }.orEmpty(),
                // A registration that is running is armed too: the chain it belongs to is
                // live, and the successor it is about to arm is part of it.
                states = setOf(TaskState.Kind.ENQUEUED, TaskState.Kind.RUNNING),
            )
        return when (val result = backend.operations.queryTasks(query)) {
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
        runtime.logger.e(query.cause) { "$jobId: ${query.reason}; the schedule was left alone" }
        runtime.crashReporter.report(query.cause, "background_job.query_failed")
    }

    /**
     * Cancels one registration.
     *
     * The outcome is a value rather than a report: a registration that is *running* is
     * not a failed cancellation — the backend does not stop running work, and says so
     * — while a refusal or a failure is.
     */
    private suspend fun cancelRow(id: String): CancelOutcome {
        val backend = runtime.get() ?: return CancelOutcome.REFUSED
        return when (val result = backend.operations.cancel(id)) {
            is BackendResult.Success -> {
                runtime.logger.d { "cancelled $id" }
                CancelOutcome.CANCELLED
            }

            is BackendResult.Rejected -> {
                if (result.reason == RejectionReason.WORK_ITEM_CURRENTLY_EXECUTING) {
                    runtime.logger.w { "$id is running; it was not cancelled" }
                    CancelOutcome.RUNNING
                } else {
                    runtime.logger.e { "the scheduler refused to cancel $id: ${result.reason}" }
                    runtime.crashReporter.report(
                        IllegalStateException("The scheduler refused to cancel '$id': ${result.reason}"),
                        "background_job.cancel_failed",
                    )
                    CancelOutcome.REFUSED
                }
            }

            is BackendResult.Unsupported -> {
                runtime.logger.e { "the scheduler does not support cancellation" }
                runtime.crashReporter.report(
                    IllegalStateException("The scheduler does not support cancelling '$id'."),
                    "background_job.cancel_failed",
                )
                CancelOutcome.REFUSED
            }

            is BackendResult.Failure -> {
                runtime.logger.e(result.cause) { "cancelling $id failed" }
                runtime.crashReporter.report(result.cause, "background_job.cancel_failed")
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

    /** The lock of the armed chain of one job id. */
    private class ChainLock {
        val mutex = Mutex()

        /** How many callers hold it; counted under the map's own atomic update. */
        var users: Int = 0
    }
}
