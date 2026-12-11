package com.singularity.todo.update

import android.util.Log
import kotlinx.coroutines.CompletableDeferred

private const val TAG = "PlayCoreUpdateClient"

/**
 * [PlayUpdateClient] over Play Core.
 *
 * The Tasks are awaited, never read synchronously: `Task.result` blocks
 * until the Task completes, throws when it has not, and reading it on the
 * main thread is how the update path used to swallow a check that was still
 * in flight.
 */
class PlayCoreUpdateClient internal constructor(private val operations: PlayCoreOperations) : PlayUpdateClient {
    /**
     * The completion of the current download.
     *
     * The install prompt is started from two places: the install-state
     * listener, which Play calls with the current state as soon as it is
     * registered, and the resume path, which finds the finished download and
     * asks for it to be completed. Both are the same offer, and the prompt
     * must not be put in front of the user twice — and not again on every
     * foreground, either.
     *
     * The slot holds the completion that is in flight, and it is given back
     * when a completion did not happen: one that failed, and one that Play
     * refused to start. Holding it after that would strand the download for
     * the life of the process: the user could never install the update they
     * had already accepted.
     */
    private val completion = CompletionSlot()

    init {
        // A flexible update downloads in the background, and the download can
        // finish while the app is in the foreground. Play reports that through
        // the install-state listener, and the offer to install it is made
        // there; the resume path covers the case where the app was not
        // running when the download finished.
        //
        // The listener is registered once, here, because the manager holds it
        // for as long as the app lives: registering it per resume would grow
        // the manager's listener list on every foreground.
        operations.onDownloadFinished {
            // Play calls the listener on the main thread, and the completion
            // has to be started from there — so it is started here rather than
            // through a scope.
            completeUpdate()
        }
    }

    override suspend fun updateState(): PlayUpdateState {
        val state = operations.updateState()
        // The download is gone: it was installed. The next download is a
        // different one, and it may be completed on its own terms.
        if (!state.downloadCompleted) completion.release()
        return state
    }

    /**
     * Completes the downloaded update, and waits for Play's answer.
     *
     * The wait is on the completion's own answer, not on the Play Task: a
     * coroutine that is cancelled while it waits gives up the wait, and the
     * Play operation goes on — the callback that was registered with it still
     * holds the control over its outcome, and the completion is not offered a
     * second time because the wait was abandoned.
     */
    override suspend fun completeDownloadedUpdate() {
        // The answer is the failure, or null when the completion succeeded.
        // It was reported where it was seen — the callback Play answered on —
        // and the caller only needs to know that the completion did not
        // happen.
        completion.start(::startCompletion).await()
    }

    /**
     * Starts the completion and reports its failure.
     *
     * The non-suspend counterpart of [completeDownloadedUpdate], for the
     * listener: it is not a coroutine, and it must not become one.
     */
    private fun completeUpdate() {
        completion.start(::startCompletion)
    }

    /**
     * Starts the one completion, and reports how it ended.
     *
     * Play answers with a Task, and the answer comes to the callback that was
     * registered with it — not to whoever is waiting for it now. That is what
     * keeps the outcome of the completion with the operation itself: a
     * coroutine that stopped waiting does not take the answer with it.
     */
    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    private fun startCompletion(onResult: (Throwable?) -> Unit) {
        try {
            operations.startCompletion { failure ->
                if (failure != null) {
                    Log.w(TAG, "Play could not complete the downloaded update", failure)
                }
                onResult(failure)
            }
        } catch (e: Exception) {
            // Play threw before it answered. The completion did not happen,
            // so the next resume may try again.
            Log.w(TAG, "Play could not complete the downloaded update", e)
            onResult(e)
        }
    }
}

/**
 * The completion of a downloaded update: one at a time, and the claim is
 * given back when it did not happen.
 *
 * The two paths that start the completion — the install-state listener and
 * the resume path — are the same offer, and the prompt must not be put in
 * front of the user twice. The claim is taken before the completion starts
 * and given back when it did not happen, so a failed completion can be
 * retried.
 *
 * The claim is *not* given back when the coroutine that waits for the answer
 * is cancelled: a cancelled wait is not a cancelled completion. Play's Task
 * goes on, the registered callback still holds the answer, and the claim is
 * given back by that answer — if the completion failed.
 */
internal class CompletionSlot {
    private val lock = Any()

    /** The completion that is in flight, and the answer it will have. */
    private var outcome: CompletableDeferred<Throwable?>? = null

    /**
     * Starts the completion, or joins the one that is already in flight.
     *
     * [begin] is called with the callback that receives the answer. The
     * answer may come before [begin] returns, and a start that failed comes
     * through the same callback: a completion that did not happen gives the
     * claim back, and the answer is what says so.
     */
    fun start(begin: (onResult: (Throwable?) -> Unit) -> Unit): CompletableDeferred<Throwable?> =
        synchronized(lock) {
            outcome?.let { return@synchronized it }
            val deferred = CompletableDeferred<Throwable?>()
            outcome = deferred
            begin { failure -> finish(deferred, failure) }
            deferred
        }

    /**
     * The answer of the completion.
     *
     * A failure gives the claim back: the completion did not happen, and the
     * next attempt may try again. A success keeps it: the install prompt is
     * not put in front of the user twice.
     */
    private fun finish(
        deferred: CompletableDeferred<Throwable?>,
        failure: Throwable?,
    ) {
        if (failure != null) {
            synchronized(lock) {
                if (outcome === deferred) outcome = null
            }
        }
        deferred.complete(failure)
    }

    /**
     * Gives the claim back: the download is gone, so the next download is a
     * different one and may be completed on its own terms.
     */
    fun release() {
        synchronized(lock) { outcome = null }
    }
}
