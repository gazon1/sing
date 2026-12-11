@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The completion of a downloaded update is started once.
 *
 * The rule lives in the client, and the client used to be reachable only
 * through Play Core's `AppUpdateManager` — whose `Task` and `AppUpdateInfo`
 * cannot be built outside Play Core. So the rule that decides *whether* the
 * install prompt is offered was the one rule the JVM suite could not reach.
 *
 * The client now talks to a narrow operations port, and this test drives it:
 * the two paths that start the completion, the completion that fails, and
 * the completion that is cancelled.
 */
@Tag("fast")
class PlayCoreUpdateClientTest {
    // ── The check that has not answered ───────────────────────────────────────

    @Test
    fun `the state read waits for the answer Play has not given yet`() =
        clientTest {
            val answer = CompletableDeferred<Unit>()
            val operations = FakePlayCoreOperations(available = true, pending = answer)
            val client = PlayCoreUpdateClient(operations)

            val state = async { client.updateState() }
            runCurrent()

            // The check has not answered, and the client has not made an
            // answer up. A Task that has not completed is not an answer of
            // "no update" — reading it as one is what silenced the update
            // path before, and reading it synchronously is what could throw.
            assertFalse(state.isCompleted)

            // Play answers: there is an update.
            answer.complete(Unit)
            assertTrue(state.await().updateAvailable)
        }

    @Test
    fun `the caller is not held while Play thinks`() =
        clientTest {
            val answer = CompletableDeferred<Unit>()
            val operations = FakePlayCoreOperations(pending = answer)
            val client = PlayCoreUpdateClient(operations)

            val state = async { client.updateState() }
            runCurrent()

            // The read suspended, so the caller got its thread back. The
            // check used to be read through `Task.result`, which blocks the
            // thread it is read on until the Task completes — on the main
            // thread, on every resume.
            assertFalse(state.isCompleted)

            answer.complete(Unit)
            assertFalse(state.await().updateAvailable)
        }

    @Test
    fun `a failed check is a failure and not an answer of no update`() =
        clientTest {
            val operations = FakePlayCoreOperations(failure = IllegalStateException("the Play Task failed"))
            val client = PlayCoreUpdateClient(operations)

            var thrown: IllegalStateException? = null
            try {
                client.updateState()
            } catch (e: IllegalStateException) {
                thrown = e
            }

            // The failure travels to the caller, which is the only one that
            // can tell a failed query from an answer of "no update".
            assertNotNull(thrown)
        }

    // ── The completion ────────────────────────────────────────────────────────

    @Test
    fun `the completion is started once`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            val client = PlayCoreUpdateClient(operations)

            client.completeDownloadedUpdate()
            client.completeDownloadedUpdate()

            // The install prompt is not put in front of the user twice.
            assertEquals(1, operations.completions)
        }

    @Test
    fun `the listener and the resume path are the same offer`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            val client = PlayCoreUpdateClient(operations)

            // Play reports the finished download through its listener, and
            // the resume path finds the same download.
            operations.finishDownload()
            client.completeDownloadedUpdate()

            assertEquals(1, operations.completions)
        }

    @Test
    fun `a failed completion is retried`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            operations.failures.add(IllegalStateException("Play refused the completion"))
            val client = PlayCoreUpdateClient(operations)

            client.completeDownloadedUpdate()
            client.completeDownloadedUpdate()

            // The completion did not happen, so the next attempt may try
            // again — the download is not stranded.
            assertEquals(2, operations.completions)
        }

    @Test
    fun `a cancelled completion is retried`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            operations.failures.add(CancellationException("the resume was cancelled"))
            val client = PlayCoreUpdateClient(operations)

            var cancelled: CancellationException? = null
            try {
                client.completeDownloadedUpdate()
            } catch (e: CancellationException) {
                cancelled = e
            }
            assertNotNull(cancelled)

            // A cancelled completion is a completion that did not happen: the
            // claim is given back, and the next resume may try again.
            client.completeDownloadedUpdate()
            assertEquals(2, operations.completions)
        }

    @Test
    fun `the claim is given back when the completion did not happen`() {
        val guard = CompletionGuard()

        // The claim is taken by the first attempt, and the second attempt
        // finds it taken: the install prompt is not put in front of the user
        // twice.
        assertTrue(guard.claim())
        assertFalse(guard.claim())

        // A completion that was cancelled — or that failed — did not happen,
        // so the claim is given back. Holding it would strand the download
        // for the life of the process: the user could never install the
        // update they had already accepted.
        guard.release()
        assertTrue(guard.claim())
        assertTrue(guard.isClaimed)
    }

    @Test
    fun `a completion the listener could not start is retried`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            operations.asyncFailure = IllegalStateException("Play refused the completion")
            val client = PlayCoreUpdateClient(operations)

            operations.finishDownload()
            client.completeDownloadedUpdate()

            // The listener's completion did not happen either, so the resume
            // path may still offer the install prompt.
            assertEquals(2, operations.completions)
        }

    @Test
    fun `the next download may be completed on its own terms`() =
        clientTest {
            val operations = FakePlayCoreOperations()
            val client = PlayCoreUpdateClient(operations)

            client.completeDownloadedUpdate()

            // The download is gone: it was installed. The next download is a
            // different one, and it may be completed on its own terms.
            operations.downloaded = false
            client.updateState()
            client.completeDownloadedUpdate()

            assertEquals(2, operations.completions)
            assertEquals(1, operations.stateRequests)
        }

    /**
     * The test's own scheduler.
     *
     * `runTest` without a context takes the scheduler of the mocked
     * `Dispatchers.Main`, and `UpdateDiGraphTest` mocks it for the whole
     * class — so the work of two classes can land in one queue. A dispatcher
     * that is given a scheduler of its own never consults the global one.
     */
    private fun clientTest(body: suspend TestScope.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runTest(StandardTestDispatcher(scheduler)) { body() }
    }
}

/**
 * Play Core's three operations, without Play Core.
 *
 * The client counts what it was asked to do, and answers what the test needs
 * it to answer: a failure, a finished download, or a state.
 */
private class FakePlayCoreOperations(
    var downloaded: Boolean = false,
    /** Whether Play says there is an update, once it has answered. */
    private val available: Boolean = false,
    /** The answer Play has not given yet. The read waits for it. */
    private val pending: CompletableDeferred<Unit>? = null,
    /** The failure the read throws, when the Task failed. */
    private val failure: Throwable? = null,
) : PlayCoreOperations {
    var stateRequests = 0
        private set

    var completions = 0
        private set

    /** The failures the completions throw, one per attempt, in order. */
    val failures = ArrayDeque<Throwable>()

    /** The failure the listener's completion reports, when it reports one. */
    var asyncFailure: Throwable? = null

    private var downloadFinished: (() -> Unit)? = null

    override suspend fun updateState(): PlayUpdateState {
        stateRequests++
        pending?.await()
        failure?.let { throw it }
        return PlayUpdateState(
            updateAvailable = available,
            flexibleAllowed = true,
            downloadCompleted = downloaded,
        )
    }

    override suspend fun completeDownloadedUpdate() {
        completions++
        failures.removeFirstOrNull()?.let { throw it }
    }

    override fun completeDownloadedUpdateAsync(onResult: (Throwable?) -> Unit) {
        completions++
        onResult(asyncFailure)
    }

    override fun onDownloadFinished(callback: () -> Unit) {
        downloadFinished = callback
    }

    /** What Play does when a download finishes. */
    fun finishDownload() {
        downloadFinished?.invoke()
    }
}
