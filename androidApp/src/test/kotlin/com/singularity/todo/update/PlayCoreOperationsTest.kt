package com.singularity.todo.update

import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The answer of a Play Task, read the way the completion reads it.
 *
 * The mapping from Play's Task onto the failure the app acts on is the one
 * place where a Play state can be read wrongly: the client's own rule — one
 * completion, and a claim that is given back when the completion did not
 * happen — is only as good as the answer it is given.
 *
 * Play's own Task factories build the three answers, so the test reads the
 * real Task and not a stand-in for it.
 */
@Tag("fast")
class PlayCoreOperationsTest {
    @Test
    fun `a succeeded completion carries no failure`() {
        val task = Tasks.forResult<Void>(null)

        // The completion happened: there is nothing to report, and the claim
        // on the downloaded update stays where it is — the prompt is not put
        // in front of the user twice.
        assertNull(task.completionFailure())
    }

    @Test
    fun `a failed completion carries the failure Play reported`() {
        val failure = IllegalStateException("Play refused the completion")
        val task = Tasks.forException<Void>(failure)

        // The failure is Play's own, and it is what gives the claim back.
        assertSame(failure, task.completionFailure())
    }

    @Test
    fun `a cancelled completion is a failure and not a completion that happened`() {
        val task = Tasks.forCanceled<Void>()

        // Play reports the cancellation in the Task itself: the exception is
        // null, exactly as it is for a Task that succeeded. An answer that
        // reads only the exception would read this one as a completion that
        // happened — and the update the user had downloaded could never be
        // installed.
        assertNull(task.exception)

        val failure = task.completionFailure()
        assertInstanceOf(CancellationException::class.java, failure)
    }
}
