package com.singularity.todo.core.sync

import com.singularity.todo.core.sync.work.SyncWorkScheduler
import kotlin.time.Duration

/**
 * Desktop [SyncPeriodicTrigger]: the app's own background work scheduler.
 *
 * ## What changed here
 *
 * This used to be the delay loop ([DelayLoopSyncPeriodicTrigger]): a coroutine in the
 * application scope that slept for the interval and asked for a cycle. The loop had two
 * properties that a scheduler does not have — the schedule existed only while the process
 * lived, and nothing about it was visible to the rest of the app.
 *
 * Now the periodic sync is an ordinary background job: it is armed in the same durable
 * backend as every other background job, it survives a restart of the application, and
 * the sync engine's own trigger is the only thing that has to change to arm it.
 *
 * The delay loop stays in the codebase: the Google calendar sync still uses it, on every
 * platform, because that job has no catalogue entry and no schedule of its own.
 */
internal class JvmSyncPeriodicTrigger(private val scheduler: SyncWorkScheduler) : SyncPeriodicTrigger {
    override fun start(interval: Duration) {
        scheduler.enqueuePeriodic(interval.inWholeMilliseconds)
    }

    override fun stop() {
        scheduler.cancelPeriodic()
    }
}
