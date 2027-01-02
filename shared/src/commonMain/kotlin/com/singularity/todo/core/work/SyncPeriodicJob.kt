package com.singularity.todo.core.work

import com.singularity.todo.core.sync.SyncRepository

/**
 * The periodic sync: the sync cycle, run on an interval.
 *
 * ## What this identity is for
 *
 * The id is the *application-level* name of the polling half of the sync schedule: the
 * work the application arms to ask the server whether anything changed while the
 * application was not looking.
 *
 * It is a name of its own, and that is the point: the polling and the immediate push are
 * two independent resources, and a cancellation of one must not take the other with it.
 * The sign-in with automatic sync switched off is the case that shows it — the session
 * arrives, the bridge asks for the immediate push, and the runner cancels the polling
 * because the settings say "no background sync". With one shared identity the push went
 * with it and the sync cycle the sign-in asked for never ran; with two identities the push
 * survives, exactly as it does on Android, whose one-shot and periodic work are two
 * different unique work names (#4113).
 *
 * The cycle itself — what it pushes, what it pulls and what a failure means — lives in
 * [SyncCycleJob]; this class is the name of one of the two ways it is scheduled.
 */
class SyncPeriodicJob(syncRepository: SyncRepository) : SyncCycleJob(syncRepository) {
    override val id: String = ID

    companion object {
        /** The identity of the periodic sync. */
        const val ID = "sync-periodic"
    }
}
