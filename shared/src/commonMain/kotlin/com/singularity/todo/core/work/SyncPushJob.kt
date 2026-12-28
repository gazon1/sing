package com.singularity.todo.core.work

import com.singularity.todo.core.sync.SyncRepository

/**
 * The immediate sync push: the sync cycle, run once, now.
 *
 * ## What this identity is for
 *
 * The id is the *application-level* name of the reactive half of the sync schedule: the
 * work the application asks for when something changed locally and wants it delivered now.
 * It is a name a cancellation can address, and it is a name the catalogue resolves to the
 * job that runs the cycle.
 *
 * It is deliberately **not** the name of the polling schedule: the periodic sync has its
 * own identity ([SyncPeriodicJob]), so that cancelling the polling leaves a pending push
 * alone. One name for both made the two kinds of work one resource, and a sign-in with
 * automatic sync switched off lost its push because the runner cancelled the polling
 * (#4113).
 *
 * The cycle itself — what it pushes, what it pulls and what a failure means — lives in
 * [SyncCycleJob]; this class is the name of one of the two ways it is scheduled.
 */
class SyncPushJob(syncRepository: SyncRepository) : SyncCycleJob(syncRepository) {
    override val id: String = ID

    companion object {
        /** The identity of the immediate push. */
        const val ID = "sync-push"
    }
}
