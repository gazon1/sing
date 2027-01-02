package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.sync.SyncOutcome
import com.singularity.todo.core.sync.SyncRepository

/**
 * One full sync cycle — push **and** pull — as a [BackgroundJob].
 *
 * ## Why this is not `SyncOutboxWorker`
 *
 * `SyncOutboxWorker` is Android-only and stays where it is: it maps [SyncOutcome] onto
 * WorkManager `Result.retry()` with a `runAttemptCount` cap, which is a platform concern.
 * What was missing was a Desktop path, and the old `NoopSyncWorkScheduler` provided one that
 * did nothing — `SyncEngine` called `enqueuePush()` on every sign-in and the patches stayed
 * queued with no trace.
 *
 * So the *cycle* lives here in common code and both platforms reach it: Android through its
 * worker, Desktop through its own durable scheduler. That is the "one background cycle,
 * two platforms" shape the worker KDoc already argues for when it routes through
 * [SyncRepository] instead of the engine.
 *
 * ## The cycle belongs to the coordinator, not to this job
 *
 * [SyncRepository.syncOnce] is the coordinator's own entry point: it asks
 * `SyncCoordinator` for a cycle and waits for that cycle to finish. Nothing here decides
 * *which* profile or account the cycle runs under — the coordinator resolves the scope at
 * cycle time, from the session and the active profile, and refuses to start a cycle while
 * an account switch holds the cycle still.
 *
 * That is what keeps a scheduled sync from being a second, unguarded path to the cycle: the
 * job cannot start a cycle of its own, and two scheduled syncs for the same scope collapse
 * into one cycle inside the coordinator rather than two cycles side by side.
 *
 * ## One cycle, two identities
 *
 * The cycle is one piece of work, and it is scheduled in two ways that answer different
 * questions: *reactive* ("something changed locally, deliver it now") and *polling*
 * ("nothing changed, but the server may have"). Those are two different pieces of
 * background work, and each needs its own name: a name is what a cancellation addresses,
 * and one name for both means that cancelling the polling cancels the pending push with
 * it. That is the coupling #4113 removed, and the two subclasses are its answer:
 * [SyncPushJob] for the immediate push and [SyncPeriodicJob] for the polling.
 *
 * ## What the outcome means to the scheduler
 *
 * The mapping is [toJobOutcome]: a partial failure is a failure, a refusal by the server is
 * permanent, and a network that was down is worth another attempt. Each platform turns
 * those two kinds of failure into its own retry mechanism; which failures are permanent is
 * decided here, once.
 */
sealed class SyncCycleJob(private val syncRepository: SyncRepository) : BackgroundJob {
    override suspend fun run(): JobOutcome {
        val outcome = syncRepository.syncOnce()
        log(outcome)
        return outcome.toJobOutcome()
    }

    private fun log(outcome: SyncOutcome) {
        if (outcome is SyncOutcome.Completed) {
            val push = outcome.push.getOrNull()
            logger.d {
                "sync cycle: processed=${push?.processed}, " +
                    "succeeded=${push?.succeeded}, failed=${push?.failed}"
            }
        } else {
            logger.d { "sync cycle: $outcome" }
        }
    }

    private companion object {
        private val logger = Logger.withTag("SyncCycleJob")
    }
}
