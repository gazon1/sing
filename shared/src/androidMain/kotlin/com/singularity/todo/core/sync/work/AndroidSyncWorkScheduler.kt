package com.singularity.todo.core.sync.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Android implementation of [SyncWorkScheduler] backed by WorkManager.
 *
 * Uses `ExistingWorkPolicy.KEEP` for the one-shot job and
 * `ExistingPeriodicWorkPolicy.UPDATE` for the periodic one, so repeated calls while a
 * job is in flight are idempotent rather than stacking duplicate syncs, and a re-arm
 * with a new interval takes effect instead of being dropped by the old request.
 *
 * ## The two names are the two application-level identities
 *
 * The one-shot is registered under [SyncOutboxWorker.WORK_NAME] and the periodic under
 * [SyncOutboxWorker.PERIODIC_WORK_NAME]: two names, so cancelling one leaves the other
 * alone. They are the Android side of the same two identities the desktop uses — the
 * immediate push (`sync-push`) and the polling (`sync-periodic`) — and the observable
 * contract is the same on both platforms: cancelling the polling does not cancel a
 * pending push (#4113).
 */
class AndroidSyncWorkScheduler(private val context: Context) : SyncWorkScheduler {
    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    private val constraints =
        Constraints
            .Builder()
            .setRequiresBatteryNotLow(true)
            .build()

    override fun enqueuePush() {
        val request =
            OneTimeWorkRequestBuilder<SyncOutboxWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    30,
                    TimeUnit.SECONDS,
                ).build()

        workManager.enqueueUniqueWork(
            SyncOutboxWorker.WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    override fun cancelPush() {
        workManager.cancelUniqueWork(SyncOutboxWorker.WORK_NAME)
    }

    override fun enqueuePeriodic(intervalMillis: Long) {
        // WorkManager clamps a periodic request to at least 15 minutes and refuses
        // a flex shorter than 5. Ask for less than that and it throws at enqueue
        // time, taking the session-change collector down with it.
        val period = maxOf(intervalMillis, MIN_PERIODIC_MILLIS)
        val request =
            PeriodicWorkRequestBuilder<SyncOutboxWorker>(period, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    30,
                    TimeUnit.SECONDS,
                ).build()

        workManager.enqueueUniquePeriodicWork(
            SyncOutboxWorker.PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    override fun cancelPeriodic() {
        workManager.cancelUniqueWork(SyncOutboxWorker.PERIODIC_WORK_NAME)
    }

    private companion object {
        /** WorkManager's documented minimum for a periodic request. */
        const val MIN_PERIODIC_MILLIS = 15 * 60 * 1000L
    }
}
