package com.singularity.todo.core.sync.work

/**
 * Port for scheduling sync jobs via the platform's background job scheduler.
 *
 * Android: delegates to [androidx.work.WorkManager].
 * JVM:     the application's own durable scheduler — the Room-backed KMP WorkManager
 *          backend over the application's own database.
 *
 * Two jobs, not one, because they answer different questions:
 *
 * - [enqueuePush] is *reactive*: the app has a local change and wants it delivered.
 *   Fires once, as soon as the constraints allow.
 * - [enqueuePeriodic] is *polling*: nothing has changed locally, but the server may
 *   have. Fires on an interval, and survives process death.
 *
 * They are two *independent* pieces of work: each is registered under its own
 * application-level identity, so cancelling one of them leaves the other alone. The
 * identity is the same on both platforms — the immediate push and the polling — even
 * though the mechanisms differ.
 */
interface SyncWorkScheduler {
    /**
     * Enqueues a one-shot push job.
     * Uses `ExistingWorkPolicy.KEEP` — subsequent calls while a job is running
     * are idempotent; the running job completes before the new one starts.
     *
     * The push has an identity of its own: cancelling the periodic sync does not
     * cancel a push that is waiting to run.
     */
    fun enqueuePush()

    /**
     * Cancels any pending push job.
     */
    fun cancelPush()

    /**
     * Enqueues (or re-arms) the periodic sync job at the given [interval].
     *
     * A re-arm with the same interval does not stack a second job on top of the first,
     * and a re-arm with a different interval takes effect: the request that is armed
     * is the one the interval says.
     */
    fun enqueuePeriodic(intervalMillis: Long)

    /**
     * Cancels the periodic sync job.
     */
    fun cancelPeriodic()
}
