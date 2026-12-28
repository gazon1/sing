package com.singularity.todo.core.sync.work

import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.JobSchedule
import com.singularity.todo.core.work.SyncPeriodicJob
import com.singularity.todo.core.work.SyncPushJob
import kotlin.time.Duration

/**
 * The Desktop [SyncWorkScheduler].
 *
 * Replaces `NoopSyncWorkScheduler`, whose every method was a comment saying there was no
 * background scheduler here. `SyncEngine` calls `enqueuePush()` on every sign-in, so on
 * Desktop that was a patch queue that never drained — and no error anywhere, because a
 * no-op that is bound looks exactly like a no-op that works.
 *
 * ## Why it stays an adapter rather than being deleted
 *
 * `SyncEngine` is written against `SyncWorkScheduler` for good reason: it is the port, and
 * Android's implementation of it is WorkManager-backed and survives process death. Deleting
 * the port would mean either giving up that guarantee on Android or rewriting the engine's
 * call sites against a scheduler that cannot honour them. The adapter is the smaller,
 * reversible change.
 *
 * ## Two identities, because the two questions are two resources
 *
 * [enqueuePush] answers "something changed locally, deliver it now" and
 * [enqueuePeriodic] answers "nothing changed, ask the server anyway". They are two
 * different pieces of background work, and each is registered under its own
 * application-level identity: the immediate push under [SyncPushJob.ID] and the polling
 * under [SyncPeriodicJob.ID].
 *
 * That is what makes the two independently addressable: [cancelPush] cancels the push and
 * nothing else, and [cancelPeriodic] cancels the polling and leaves a pending push alone.
 * The two used to share one identity, and the coupling was measured, not argued: the
 * runner cancels the polling when the scope goes away or when the user turns auto-sync
 * off, and that cancellation took the pending sign-in push with it — so a sign-in with
 * auto-sync off never ran its sync cycle on the desktop, while Android (whose one-shot
 * and periodic work are two different unique work names) ran it. The split is #4113.
 *
 * ### Who calls what
 *
 * There are exactly two production callers on this side, and each touches one identity:
 *
 * - `SyncAuthBridge` reacts to the session: signed in is [enqueuePush], and signed out,
 *   anonymous or *loading* is [cancelPush].
 * - `SyncRunner` reacts to the scope and to the auto-sync settings: [enqueuePeriodic] when
 *   the scope is active and auto-sync is on, [cancelPeriodic] when it is not.
 *
 * The identities are the *same* on both platforms, even though the mechanisms are not:
 * Android registers the one-shot under `SyncOutboxWorker.WORK_NAME` and the polling under
 * `SyncOutboxWorker.PERIODIC_WORK_NAME`, the desktop under [SyncPushJob.ID] and
 * [SyncPeriodicJob.ID]. What the caller observes is the same contract on both: the push
 * is a push, the polling is a polling, and neither cancellation touches the other.
 *
 * ## What Desktop gets now
 *
 * The schedule is armed in the application's own database, so it survives the exit of the
 * application: the next start finds the chain armed and the work runs at its boundary.
 *
 * The schedule still only runs while the application is open: the desktop has no operating
 * system behind it to wake the process up, so nothing runs *at* a boundary that passes
 * while the app is closed. The boundary is kept, and the cycle that was missed is caught
 * up by **one** late run when the app comes back — not once per missed boundary: the
 * successor of the cycle that ran is the next boundary after that moment.
 */
class JvmSyncWorkScheduler(private val background: BackgroundWorkScheduler) : SyncWorkScheduler {
    override fun enqueuePush() {
        background.runNow(SyncPushJob.ID)
    }

    override fun cancelPush() {
        background.cancel(SyncPushJob.ID)
    }

    override fun enqueuePeriodic(intervalMillis: Long) {
        background.schedule(SyncPeriodicJob.ID, JobSchedule.Periodic(Duration.parse("${intervalMillis}ms")))
    }

    override fun cancelPeriodic() {
        background.cancel(SyncPeriodicJob.ID)
    }
}
