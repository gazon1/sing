package com.singularity.todo.update

import android.app.Activity
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import kotlinx.coroutines.tasks.await

/**
 * The Play operations the Activity host needs.
 *
 * The Activity is not one of them: it is an argument of [startFlow] and of
 * nothing else. The check Play answers suspends, and an Activity that is held
 * across a suspension is an Activity that cannot be destroyed — the host
 * would offer the flow on an Activity that is already gone.
 *
 * The port exists for the same reason `PlayCoreOperations` exists: Play
 * Core's own types cannot be built outside Play Core, so the rule that
 * decides whether the flow is started has to sit behind something a JVM test
 * can fake.
 */
internal interface PlayUpdateFlowOperations {
    /**
     * Asks Play whether there is an update that may run as a flexible one.
     *
     * Suspends until Play answers. The answer is not cached: the update may
     * disappear between the check and the offer.
     */
    suspend fun hasFlexibleUpdate(): Boolean

    /**
     * Starts the Play update flow on the Activity and waits for its answer.
     *
     * The answer is the Activity result of the flow: `Activity.RESULT_OK`
     * when the user accepted the update, `Activity.RESULT_CANCELED` when
     * they refused it, and `RESULT_IN_APP_UPDATE_FAILED` when Play could not
     * ask for the confirmation at all.
     */
    suspend fun startFlow(activity: Activity): Int
}

/**
 * The Play update flow, over Play Core.
 *
 * The update the check found is kept, so that the flow offers the very update
 * that was checked: asking Play a second time could answer with a different
 * update — or with none.
 */
internal class PlayUpdateFlowOperationsImpl(private val manager: AppUpdateManager) : PlayUpdateFlowOperations {
    private var checkedUpdate: AppUpdateInfo? = null

    override suspend fun hasFlexibleUpdate(): Boolean {
        val info = manager.requestAppUpdateInfo()
        checkedUpdate = info
        // The update can disappear between the check and the offer — Play
        // withdraws an update, or the app was updated in the meantime. The
        // flow is started only for an update that is still there and is
        // still allowed to run as a flexible one.
        return info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
            info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
    }

    override suspend fun startFlow(activity: Activity): Int {
        val info = checkedUpdate ?: manager.requestAppUpdateInfo()
        val options = AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
        return manager.startUpdateFlow(info, activity, options).await()
    }
}
