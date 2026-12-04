package com.singularity.todo.core.coroutines

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The queue that orders writes per target.
 *
 * Two properties matter and they pull in opposite directions: a write that dies must
 * not hold the queue forever, and a write that dies must not let a newer write
 * overtake an older one that is still running. The queue keeps a dying write's place
 * until the write before it finishes, so the second property survives the first.
 */
@Tag("fast")
class KeyedWriteQueueTest {
    /**
     * The scope the writes run on.
     *
     * It is a scope of its own with a supervisor and a failure handler: a write that
     * fails must not take the scope with it, and a failure that nobody awaits must
     * not become the test's own failure.
     */
    private fun TestScope.writerScope(): CoroutineScope =
        CoroutineScope(
            StandardTestDispatcher(testScheduler) +
                SupervisorJob() +
                CoroutineExceptionHandler { _, _ -> },
        )

    @Test
    fun `a write cancelled before it starts never runs`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)
            val ran = CompletableDeferred<Unit>()

            val job = queue.launch("task-1") { ran.complete(Unit) }
            job.cancel()
            advanceUntilIdle()

            assertFalse(ran.isCompleted, "a write cancelled before it starts must not run")
            assertTrue(queue.activeTargets.isEmpty(), "a cancelled write must not keep the queue")
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `a write cancelled while it waits for the previous one never runs`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)
            val gate = CompletableDeferred<Unit>()
            queue.launch("task-1") { gate.await() }
            advanceUntilIdle()

            val secondRan = CompletableDeferred<Unit>()
            val second = queue.launch("task-1") { secondRan.complete(Unit) }
            advanceUntilIdle()
            second.cancel()
            advanceUntilIdle()

            assertFalse(secondRan.isCompleted, "a cancelled write must not run")
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `a cancelled waiting write frees its slot only after the previous write completes`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)
            val gate = CompletableDeferred<Unit>()
            queue.launch("task-1") { gate.await() }
            advanceUntilIdle()

            val second = queue.launch("task-1") { }
            advanceUntilIdle()
            second.cancel()
            advanceUntilIdle()

            assertTrue(
                "task-1" in queue.activeTargets,
                "the slot must stay taken while the previous write is still running",
            )

            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(
                queue.activeTargets.isEmpty(),
                "the slot must be freed once the previous write has completed",
            )
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `a write after a cancelled one still waits for the running write`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)
            val order = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()
            queue.launch("task-1") {
                order += "first"
                gate.await()
            }
            advanceUntilIdle()

            val second = queue.launch("task-1") { order += "second" }
            advanceUntilIdle()
            second.cancel()
            advanceUntilIdle()

            queue.launch("task-1") { order += "third" }
            advanceUntilIdle()

            assertEquals(listOf("first"), order, "a write must not overtake the running one")

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals(
                listOf("first", "third"),
                order,
                "the cancelled write leaves a gap the next one may not fill early",
            )
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `a write that fails releases its slot`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)

            val failure =
                assertFailsWith<IllegalStateException> {
                    queue.async("task-1") { throw IllegalStateException("write failed") }.await()
                }
            advanceUntilIdle()

            assertEquals("write failed", failure.message)
            assertTrue(queue.activeTargets.isEmpty(), "a failed write must not keep the queue")
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `several cancels in a row leave the queue empty and the next write running`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)

            repeat(5) { queue.launch("task-1") { }.cancel() }
            advanceUntilIdle()

            assertTrue(queue.activeTargets.isEmpty(), "cancelled writes must not keep the queue")

            val ran = CompletableDeferred<Unit>()
            queue.launch("task-1") { ran.complete(Unit) }
            advanceUntilIdle()

            assertTrue(ran.isCompleted, "a cancelled write must not block the next one")
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `writes of different targets do not wait for each other`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)
            val gate = CompletableDeferred<Unit>()
            queue.launch("task-1") { gate.await() }
            advanceUntilIdle()

            val otherRan = CompletableDeferred<Unit>()
            queue.launch("task-2") { otherRan.complete(Unit) }
            advanceUntilIdle()

            assertTrue(otherRan.isCompleted, "a write of another target must not wait")
            gate.complete(Unit)
            advanceUntilIdle()
            scope.cancel()
            advanceUntilIdle()
        }

    @Test
    fun `the queue is empty after all the writes have finished`() =
        runTest {
            val scope = writerScope()
            val queue = KeyedWriteQueue(scope)

            repeat(3) { index -> queue.launch("task-$index") { } }
            advanceUntilIdle()

            assertTrue(queue.activeTargets.isEmpty(), "the queue must clean up after the writes")
            scope.cancel()
            advanceUntilIdle()
        }

    /**
     * The place in the queue is taken when the write is *asked for*, not when it starts.
     *
     * A write started on a background scope begins when the dispatcher gets to it, so a
     * write asked for later can reach the repository first. These two schedulers are
     * driven apart on purpose: the write asked for first runs last, and the write asked
     * for second runs first.
     */
    @Test
    fun `the write asked for first lands first even when it starts last`() =
        runTest {
            val writerScheduler = TestCoroutineScheduler()
            val newerScheduler = TestCoroutineScheduler()
            val writerScope = CoroutineScope(StandardTestDispatcher(writerScheduler) + Job())
            val newerScope = CoroutineScope(StandardTestDispatcher(newerScheduler) + Job())
            val queue = KeyedWriteQueue(writerScope)
            val written = mutableListOf<String>()

            // The write asked for first — and its scope is busy, so the coroutine that
            // carries it does not start yet.
            queue.launch(TARGET) { written += "older" }

            // The newer write is asked for second, on a scope that runs right away.
            queue.launchOn(TARGET, newerScope) { written += "newer" }

            newerScheduler.runCurrent()
            assertEquals(
                emptyList(),
                written,
                "the newer write must wait for the older one, however late the older one starts",
            )

            // The older write finally starts; the newer one follows it.
            writerScheduler.runCurrent()
            newerScheduler.runCurrent()

            assertEquals(
                listOf("older", "newer"),
                written,
                "the writes must land in the order they were asked for, not the order they started in",
            )

            writerScope.cancel()
            newerScope.cancel()
        }

    /**
     * A write of an owner that dies before the write ran must not hold the queue.
     */
    @Test
    fun `a write that dies before it runs does not hold the queue`() =
        runTest {
            val scope = writerScope()
            val ownerScope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val queue = KeyedWriteQueue(scope)
            val written = mutableListOf<String>()

            // A write of the owner's scope, queued but not started.
            queue.launchOn(TARGET, ownerScope) { written += "cancelled" }
            // The owner goes away before the write ran.
            ownerScope.cancel()
            advanceUntilIdle()

            // The next write of the same target goes through.
            queue.launch(TARGET) { written += "later" }
            advanceUntilIdle()

            assertEquals(
                listOf("later"),
                written,
                "a write that died must not hold the queue: the next write has to go",
            )

            scope.cancel()
            advanceUntilIdle()
        }

    /**
     * A write that dies keeps its place until the write before it is done.
     *
     * Three details of one task, asked for in that order: the first one's write is held
     * at the repository, the second one's write is cancelled with its owner, and the
     * third one is asked for last.
     *
     * The second write writes nothing, so it is tempting to let the third one past it
     * right away. But the first write is still running, and the third one would then
     * land *before* it: the older value would arrive last and undo the newer edit.
     */
    @Test
    fun `a write that dies does not let a newer one overtake a write that is still running`() =
        runTest {
            val scope = writerScope()
            val ownerScope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val queue = KeyedWriteQueue(scope)
            val written = mutableListOf<String>()
            val gate = CompletableDeferred<Unit>()

            // The first write holds the row at the repository.
            queue.launch(TARGET) {
                gate.await()
                written += "older"
            }
            advanceUntilIdle()

            // The second write is queued behind it — and then its owner goes.
            queue.launchOn(TARGET, ownerScope) { written += "cancelled" }
            ownerScope.cancel()
            advanceUntilIdle()

            // The third write asks for its place.
            queue.launch(TARGET) { written += "newer" }
            advanceUntilIdle()

            assertEquals(
                emptyList(),
                written,
                "the newer write must not overtake the write that is still running",
            )

            // The held write is released, and the newer one follows it.
            gate.complete(Unit)
            advanceUntilIdle()
            advanceUntilIdle()

            assertEquals(
                listOf("older", "newer"),
                written,
                "the writes must land in the order they were asked for",
            )

            scope.cancel()
            advanceUntilIdle()
        }
}

/** The target the writes of one task share. */
private const val TARGET = "task:t1"
