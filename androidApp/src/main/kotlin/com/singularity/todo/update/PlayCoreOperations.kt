package com.singularity.todo.update

import com.google.android.gms.tasks.Task
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import kotlinx.coroutines.CancellationException

/**
 * The Play Core operations the update client needs.
 *
 * Narrower than `AppUpdateManager`: the app needs the update state, the
 * completion of a download, and the callback that says the download
 * finished. Play Core's own types — `AppUpdateInfo`, `Task` — cannot be built
 * outside Play Core, and an interface over the three operations can be driven
 * in a JVM test, so the rule that decides *whether* the completion is started
 * is checkable without a device and without Play.
 */
internal interface PlayCoreOperations {
    /** The current update state. Throws when Play's query fails. */
    suspend fun updateState(): PlayUpdateState

    /**
     * Starts the completion of the downloaded update.
     *
     * One operation, one Play Task, one answer: the completion is started
     * from two places — the install-state listener and the resume path — and
     * they are the same offer, so they must not be two different Tasks with
     * two different answers. The Task is registered once, and [onResult] is
     * called with the failure, or with null when the completion succeeded.
     *
     * The call does not wait for the answer: the install-state listener is not
     * a coroutine and does not become one — Play calls it on the main thread,
     * and the completion has to be started from there. A caller that waits
     * for the answer waits on the callback, not on this call.
     *
     * Throws when Play refuses to start the completion at all; the completion
     * did not happen then, and the caller may try again.
     */
    fun startCompletion(onResult: (Throwable?) -> Unit)

    /** Registers the callback Play calls when a download finishes. */
    fun onDownloadFinished(callback: () -> Unit)
}

/**
 * The Play Core operations, over Play Core.
 *
 * The mapping from Play Core's `AppUpdateInfo` onto the three booleans the
 * app acts on happens here, and here only: everything above this line speaks
 * in terms of [PlayUpdateState].
 */
internal class PlayCoreOperationsImpl(private val manager: AppUpdateManager) : PlayCoreOperations {
    override suspend fun updateState(): PlayUpdateState {
        val info = manager.requestAppUpdateInfo()
        return PlayUpdateState(
            updateAvailable = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE,
            flexibleAllowed = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE),
            downloadCompleted = info.installStatus() == InstallStatus.DOWNLOADED,
        )
    }

    override fun startCompletion(onResult: (Throwable?) -> Unit) {
        manager.completeUpdate().addOnCompleteListener { task ->
            onResult(task.completionFailure())
        }
    }

    override fun onDownloadFinished(callback: () -> Unit) {
        manager.registerListener { state ->
            if (state.installStatus() == InstallStatus.DOWNLOADED) callback()
        }
    }
}

/**
 * The failure the answer of a Play Task carries, or null when it succeeded.
 *
 * A cancelled Task is a state of its own: Play reports it in the Task, and
 * `getException()` answers null for it — the same answer a succeeded Task
 * gives. Reading only the exception would read a cancelled completion as a
 * completion that happened, and the claim on the downloaded update would
 * never be given back: the update the user had already downloaded could not
 * be installed for the life of the process.
 *
 * The cancellation of a Play Task is not the cancellation of a coroutine:
 * it is the answer that the completion did not happen, and it is reported as
 * one — as a failure the caller can retry from.
 */
internal fun Task<Void>.completionFailure(): Throwable? =
    when {
        isSuccessful -> null
        isCanceled -> CancellationException("Play cancelled the completion of the downloaded update")
        else -> exception ?: IllegalStateException("Play did not complete the downloaded update")
    }
