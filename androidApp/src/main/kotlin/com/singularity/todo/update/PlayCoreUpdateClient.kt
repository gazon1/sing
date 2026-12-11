package com.singularity.todo.update

import android.util.Log
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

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
     * Whether the completion of the current download was already started.
     *
     * The install prompt is started from two places: the install-state
     * listener, which Play calls with the current state as soon as it is
     * registered, and the resume path, which finds the finished download and
     * asks for it to be completed. Both are the same offer, and the prompt
     * must not be put in front of the user twice — and not again on every
     * foreground, either.
     *
     * It is cleared when the download is gone, which means the update was
     * installed: the next download is a different one and may be completed on
     * its own terms. It is also cleared when a completion did not happen —
     * one that failed, and one that was cancelled. A completion that was
     * cancelled is a completion that did not happen, and holding the claim
     * after it would strand the download for the life of the process: the
     * user could never install the update they had already accepted.
     */
    private val completion = CompletionGuard()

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
        if (!state.downloadCompleted) completion.release()
        return state
    }

    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    override suspend fun completeDownloadedUpdate() {
        if (!completion.claim()) return
        var completed = false
        try {
            operations.completeDownloadedUpdate()
            completed = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Play could not complete the downloaded update", e)
        } finally {
            // The claim is given back when the completion did not happen: a
            // failure, and a cancellation. A cancelled completion is a
            // completion that did not happen, and holding the claim after it
            // would strand the download for the life of the process — the
            // user could never install the update they had accepted.
            if (!completed) completion.release()
        }
    }

    /**
     * Starts the completion and reports its failure.
     *
     * The non-suspend counterpart of [completeDownloadedUpdate], for the
     * listener: it is not a coroutine, and it must not become one.
     */
    @Suppress("TooGenericExceptionCaught") // Play answers with a Task, and a Task can fail with anything
    private fun completeUpdate() {
        if (!completion.claim()) return
        try {
            operations.completeDownloadedUpdateAsync { failure ->
                if (failure != null) {
                    // The completion did not happen, so the next resume may
                    // try again.
                    completion.release()
                    Log.w(TAG, "Play could not complete the downloaded update", failure)
                }
            }
        } catch (e: Exception) {
            // Play threw before it answered. The completion did not happen,
            // so the next resume may try again.
            completion.release()
            Log.w(TAG, "Play could not complete the downloaded update", e)
        }
    }
}

/**
 * The claim that the completion of a downloaded update is started once.
 *
 * The two paths that start the completion — the install-state listener and
 * the resume path — are the same offer, and the prompt must not be put in
 * front of the user twice. The claim is taken before the completion starts
 * and given back when it did not happen, so a failed or cancelled completion
 * can be retried.
 */
internal class CompletionGuard {
    private val started = AtomicBoolean(false)

    /** Takes the claim. False when it was already taken. */
    fun claim(): Boolean = started.compareAndSet(false, true)

    /** Gives the claim back, so that the next attempt may start the completion. */
    fun release() {
        started.set(false)
    }

    /** Whether the claim is taken. */
    val isClaimed: Boolean
        get() = started.get()
}
