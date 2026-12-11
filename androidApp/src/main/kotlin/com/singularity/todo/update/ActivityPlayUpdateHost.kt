package com.singularity.todo.update

import android.app.Activity
import android.util.Log
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.ActivityResult
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import com.google.android.play.core.ktx.requestAppUpdateInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import java.lang.ref.WeakReference

private const val TAG = "ActivityPlayUpdateHost"

/**
 * [PlayUpdateHost] over an Activity.
 *
 * The Activity is held weakly, so that a check that is still in flight does
 * not keep a destroyed Activity — and everything it holds — alive. The weak
 * reference covers the window before the flow starts: from the moment
 * [startUpdateFlow] runs, the local reference below holds the Activity
 * strongly for as long as Play's dialog is on screen, and Play's own Activity
 * outlives the call anyway.
 */
class ActivityPlayUpdateHost(activity: Activity, private val manager: AppUpdateManager) : PlayUpdateHost {
    private val activityRef = WeakReference(activity)

    override val isAlive: Boolean
        get() = activityRef.get()?.let { !it.isFinishing && !it.isDestroyed } == true

    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    override suspend fun startUpdateFlow(): PlayUpdateFlowResult {
        val activity = activityRef.get() ?: return PlayUpdateFlowResult.Failed
        if (!isAlive) return PlayUpdateFlowResult.Failed

        return try {
            // The update can disappear between the check and the offer — Play
            // withdraws an update, or the app was updated in the meantime. The
            // flow is started only for an update that is still there and is
            // still allowed to run as a flexible one.
            val info = manager.requestAppUpdateInfo()
            val offerable =
                info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)
            if (!offerable) return PlayUpdateFlowResult.Failed

            val options = AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
            // The Task completes when the Play dialog is dismissed:
            // Activity.RESULT_OK when the user accepted the update,
            // Activity.RESULT_CANCELED when they refused it, and
            // ActivityResult.RESULT_IN_APP_UPDATE_FAILED when Play could not
            // ask for the confirmation at all and the flow failed.
            //
            // A refusal is an offer that was made: the dialog was in front of
            // the user. A failure is not — nothing was shown.
            when (manager.startUpdateFlow(info, activity, options).await()) {
                Activity.RESULT_OK -> PlayUpdateFlowResult.Accepted
                Activity.RESULT_CANCELED -> PlayUpdateFlowResult.Declined
                ActivityResult.RESULT_IN_APP_UPDATE_FAILED -> PlayUpdateFlowResult.Failed
                else -> PlayUpdateFlowResult.Failed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The Play update flow failed", e)
            PlayUpdateFlowResult.Failed
        }
    }
}
