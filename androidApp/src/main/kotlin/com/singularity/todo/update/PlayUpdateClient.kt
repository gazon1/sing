package com.singularity.todo.update

/**
 * What Google Play says about the update, as this app needs it.
 *
 * Deliberately not Play Core's `AppUpdateInfo`: the three facts this app
 * acts on are booleans, and a value type can be faked in a test while
 * `AppUpdateInfo` cannot be built outside Play Core.
 */
data class PlayUpdateState(
    /** Play has an update for this app. */
    val updateAvailable: Boolean,
    /** The flexible flow is allowed — the user keeps using the app while it downloads. */
    val flexibleAllowed: Boolean,
    /** A flexible update finished downloading and is waiting to be installed. */
    val downloadCompleted: Boolean,
)

/**
 * Asks Google Play about the update.
 *
 * Every method suspends. Play answers with a Task, and a Task that has not
 * completed yet is not an answer of "no update" — it is an answer that has
 * not arrived. Reading `Task.result` synchronously turned that difference
 * into "no update available", which is how an unfinished check used to
 * silence the update path.
 */
interface PlayUpdateClient {
    /**
     * The current update state.
     *
     * Suspends until Play answers, and throws when the Task fails: a failed
     * query is not an answer of "no update", and the caller has to be able
     * to tell the two apart.
     */
    suspend fun updateState(): PlayUpdateState

    /**
     * Finishes a flexible update that finished downloading, so that the user
     * can install it.
     */
    suspend fun completeDownloadedUpdate()
}

/**
 * The Activity that can host the Play update dialog.
 *
 * Play's update flow is an Activity the Play library starts, so the offer
 * needs one. The Activity stays behind this interface — the coordinator
 * only learns whether it is still alive — so a coroutine that outlives the
 * Activity holds no reference to it, and the gate's logic can be exercised
 * without a device.
 */
interface PlayUpdateHost {
    /**
     * False once the Activity is finishing or destroyed.
     *
     * Nothing may be launched on a dead Activity: Play would fail the flow,
     * and that failure is indistinguishable from the user refusing it.
     */
    val isAlive: Boolean

    /**
     * Starts the Play update flow.
     *
     * Returns what the flow answered: [PlayUpdateFlowResult.Accepted] when
     * the user accepted the update, [PlayUpdateFlowResult.Declined] when the
     * dialog was shown and the user refused it, and
     * [PlayUpdateFlowResult.Failed] when the flow never started.
     *
     * The refusal is a separate answer from the failure on purpose: a
     * refusal means the dialog was in front of the user, and a failure means
     * it never was. The cooldown follows the first and not the second.
     */
    suspend fun startUpdateFlow(): PlayUpdateFlowResult
}

/**
 * What the Play update flow answered.
 *
 * Three answers, because three different things can happen, and the caller
 * has to tell them apart: the user accepts, the user refuses, or the flow
 * never gets as far as a dialog.
 */
enum class PlayUpdateFlowResult {
    /** The user accepted the update. */
    Accepted,

    /** The dialog was shown and the user refused it. */
    Declined,

    /** The flow never started, or the update was no longer offerable. */
    Failed,
}
