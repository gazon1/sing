package com.singularity.todo.update

import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import com.google.android.play.core.ktx.requestCompleteUpdate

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
     * Starts the completion of a downloaded update and suspends until Play
     * answers. Throws when the completion failed.
     */
    suspend fun completeDownloadedUpdate()

    /**
     * Starts the completion without waiting for it.
     *
     * The install-state listener is not a coroutine and does not become one:
     * Play calls it on the main thread, and the completion has to be started
     * from there. [onResult] is called with the failure, or with null when the
     * completion succeeded.
     */
    fun completeDownloadedUpdateAsync(onResult: (Throwable?) -> Unit)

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

    override suspend fun completeDownloadedUpdate() {
        manager.requestCompleteUpdate()
    }

    override fun completeDownloadedUpdateAsync(onResult: (Throwable?) -> Unit) {
        manager.completeUpdate().addOnCompleteListener { task ->
            onResult(if (task.isSuccessful) null else task.exception)
        }
    }

    override fun onDownloadFinished(callback: () -> Unit) {
        manager.registerListener { state ->
            if (state.installStatus() == InstallStatus.DOWNLOADED) callback()
        }
    }
}
