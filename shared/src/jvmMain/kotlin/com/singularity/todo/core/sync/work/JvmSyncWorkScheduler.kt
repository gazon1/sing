package com.singularity.todo.core.sync.work

import com.singularity.todo.core.work.BackgroundWorkScheduler
import com.singularity.todo.core.work.JobSchedule
import com.singularity.todo.core.work.SyncPushJob
import kotlin.time.Duration

/**
 * The Desktop [SyncWorkScheduler], and the first version of it that does anything.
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
 * ## One caveat, stated rather than hidden
 *
 * [enqueuePush] and [enqueuePeriodic] address the same underlying job, so [cancelPush]
 * cancels the periodic schedule too, and [cancelPeriodic] cancels a pending push too.
 * They are not independent resources on Desktop, and pretending otherwise would hide a
 * real coupling.
 *
 * ### Who calls what, and where the coupling bites
 *
 * There are exactly two production callers on this side:
 *
 * - `SyncAuthBridge` reacts to the session: signed in is [enqueuePush], and signed out,
 *   anonymous or *loading* is [cancelPush].
 * - `SyncRunner` reacts to the scope and to the auto-sync settings: [enqueuePeriodic] when
 *   the scope is active and auto-sync is on, [cancelPeriodic] when it is not.
 *
 * Every [cancelPush] therefore happens in a state in which there is nothing to sync — the
 * session is not signed in — and in which the periodic sync must not run either. The
 * periodic schedule is re-armed when the session becomes active again, because the scope
 * the runner watches is derived from that same session.
 *
 * The reverse direction is not safe, and it was measured rather than argued:
 * [cancelPeriodic] — which fires when the scope goes away or when the user turns
 * auto-sync off — also drops a pending immediate push. The case that hurts is the
 * sign-in with auto-sync off: the session arrives, the bridge asks for the push, and
 * the runner cancels the whole job because the settings say "no background sync", so the
 * push of the sign-in never runs. Android does not do this — its push and its periodic
 * are two unique work names — so the desktop and Android disagree about what a sign-in
 * with auto-sync off does. `SyncLifecycleAgainstTheDurableBackendTest` measures it
 * against the real backend.
 *
 * The remedy, when the coupling has to go, is a second catalogue entry with its own worker
 * id (and the matching unique-work name on Android): one job for the immediate push and
 * one for the polling. That is a change to the *worker identity*, which is a decision of
 * the cutover and not something this adapter may take on its own.
 *
 * ## What Desktop gets now
 *
 * The schedule is armed in the application's own database, so it survives the exit of the
 * application: the next start finds the chain armed and the work runs at its boundary. The
 * caveat above is the price of it — a push and the periodic schedule are the same job, so
 * cancelling one cancels the other.
 *
 * The schedule still only runs while the application is open: the desktop has no operating
 * system behind it to wake the process up. The boundary is kept, not replayed — a cycle
 * missed because the app was closed is not run late, it is run at the next boundary.
 */
class JvmSyncWorkScheduler(private val background: BackgroundWorkScheduler) : SyncWorkScheduler {
    override fun enqueuePush() {
        background.runNow(SyncPushJob.ID)
    }

    override fun cancelPush() {
        background.cancel(SyncPushJob.ID)
    }

    override fun enqueuePeriodic(intervalMillis: Long) {
        background.schedule(SyncPushJob.ID, JobSchedule.Periodic(Duration.parse("${intervalMillis}ms")))
    }

    override fun cancelPeriodic() {
        background.cancel(SyncPushJob.ID)
    }
}
