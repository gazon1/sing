package com.singularity.todo.update

import android.app.Activity
import android.util.Log
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.install.model.ActivityResult
import kotlinx.coroutines.CancellationException
import java.lang.ref.WeakReference

private const val TAG = "ActivityPlayUpdateHost"

/**
 * [PlayUpdateHost] over an Activity.
 *
 * The Activity is held weakly, so that a check that is still in flight does
 * not keep a destroyed Activity — and everything it holds — alive. The weak
 * reference covers the window before the flow starts, and the Activity is
 * taken from it only after Play has answered: the check suspends, and an
 * Activity that is held across the suspension is an Activity that cannot be
 * destroyed. From the moment the flow starts, the local reference holds the
 * Activity strongly for as long as Play's dialog is on screen, and Play's
 * own Activity outlives the call anyway.
 */
class ActivityPlayUpdateHost internal constructor(
    activity: Activity,
    private val operations: PlayUpdateFlowOperations,
) : PlayUpdateHost {
    constructor(activity: Activity, manager: AppUpdateManager) :
        this(activity, PlayUpdateFlowOperationsImpl(manager))

    private val activityRef = WeakReference(activity)

    override val isAlive: Boolean
        get() = activityRef.get()?.let { !it.isFinishing && !it.isDestroyed } == true

    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    override suspend fun startUpdateFlow(): PlayUpdateFlowResult {
        if (!isAlive) return PlayUpdateFlowResult.Failed

        return try {
            // The check suspends until Play answers, and the Activity may be
            // destroyed while it does. The Activity is therefore taken from
            // the weak reference after the answer, and checked again there:
            // a dead Activity is not offered the flow.
            if (!operations.hasFlexibleUpdate()) return PlayUpdateFlowResult.Failed

            val activity =
                activityRef.get()?.takeUnless { it.isFinishing || it.isDestroyed }
                    ?: return PlayUpdateFlowResult.Failed

            // The Task completes when the Play dialog is dismissed:
            // Activity.RESULT_OK when the user accepted the update,
            // Activity.RESULT_CANCELED when they refused it, and
            // ActivityResult.RESULT_IN_APP_UPDATE_FAILED when Play could not
            // ask for the confirmation at all and the flow failed.
            //
            // A refusal is an offer that was made: the dialog was in front of
            // the user. A failure is not — nothing was shown.
            when (operations.startFlow(activity)) {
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
