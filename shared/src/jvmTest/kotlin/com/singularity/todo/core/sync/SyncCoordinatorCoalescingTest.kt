@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.original
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Contract of [SyncCoordinator] — the single owner of the sync cycle.
 *
 * REQ-OS-008: concurrent requests are coalesced such that at most one cycle is in
 * progress, plus at most one follow-up.
 *
 * These tests drive the real coordinator. The previous test suite
 * (`SyncRepositoryCoalescingTest`) asserted the behaviour of a *fake* that
 * duplicated the production guard in miniature, so it passed while the production
 * guard had a hole in it — the guard read `engine.status`, which the engine resets
 * between its push and pull phases, so a caller arriving in that window started a
 * second cycle. A test of a copy of the logic cannot find a bug in the logic.
 */
@Tag("fast")
class SyncCoordinatorCoalescingTest {
    private val success =
        SyncOutcome.Completed(
            push = Result.success(PushSummary(1, 1, 0)),
            pull = Result.success(PullSummary(1, 1, 0)),
        )

    /** Records how many cycles ran and how many overlapped. */
    private class CycleRecorder {
        var started = 0
        var finished = 0
        var maxConcurrent = 0
        private var concurrent = 0

        suspend fun run(): SyncOutcome {
            started++
            concurrent++
            maxConcurrent = maxOf(maxConcurrent, concurrent)
            try {
                return SyncOutcome.Completed(
                    push = Result.success(PushSummary(started, started, 0)),
                    pull = Result.success(PullSummary(started, started, 0)),
                )
            } finally {
                concurrent--
                finished++
            }
        }
    }

    private fun TestScope.scope(): AutoCloseableCoroutineScope =
        AutoCloseableCoroutineScope(StandardTestDispatcher(testScheduler))

    @Test
    fun `a single request runs exactly one cycle`() =
        runTest {
            val recorder = CycleRecorder()
            val coordinator = SyncCoordinator(runCycle = { recorder.run() }, scope = scope())

            coordinator.request()

            advanceUntilIdle()
            assertEquals(1, recorder.started)
        }

    @Test
    fun `cycles never overlap`() =
        runTest {
            val recorder = CycleRecorder()
            val coordinator = SyncCoordinator(runCycle = { recorder.run() }, scope = scope())

            val requests = (1..10).map { launch { coordinator.request() } }
            advanceUntilIdle()
            requests.forEach { it.join() }

            assertEquals(1, recorder.maxConcurrent, "two cycles ran at the same time")
        }

    @Test
    fun `ten concurrent requests produce at most one cycle plus one follow-up`() =
        runTest {
            val recorder = CycleRecorder()
            val coordinator = SyncCoordinator(runCycle = { recorder.run() }, scope = scope())

            // All ten land before the consumer gets to run: one cycle, then the single
            // conflated follow-up.
            val requests = (1..10).map { launch { coordinator.request() } }
            advanceUntilIdle()
            requests.forEach { it.join() }

            assertTrue(
                recorder.started <= 2,
                "expected at most 2 cycles for 10 requests, got ${recorder.started}",
            )
            assertTrue(recorder.started >= 1, "no cycle ran at all")
        }

    @Test
    fun `every requester is answered with an outcome, not a skip`() =
        runTest {
            val recorder = CycleRecorder()
            val coordinator = SyncCoordinator(runCycle = { recorder.run() }, scope = scope())

            val outcomes = (1..5).map { async { coordinator.request() } }
            advanceUntilIdle()
            val results = outcomes.map { it.await() }

            // The point of the redesign: a request absorbed into a running cycle is
            // answered with that cycle's result, not with "someone else is running".
            results.forEach { assertIs<SyncOutcome.Completed>(it) }
        }

    @Test
    fun `a request during a cycle receives its completion and queues one follow-up`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val followUp = CompletableDeferred<Unit>()
            var started = 0
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        started++
                        if (started == 1) {
                            gate.await()
                        } else {
                            followUp.await()
                        }
                        success
                    },
                    scope = scope(),
                )

            val first = async { coordinator.request() }
            runCurrent()
            assertEquals(1, started, "first cycle should be in flight")

            // A request lands mid-cycle. The conflated channel retains one
            // follow-up, but the caller can observe the current cycle's completion.
            val second = async { coordinator.request() }
            runCurrent()
            assertTrue(!second.isCompleted, "the mid-cycle request was answered by the running cycle")

            gate.complete(Unit)
            runCurrent()

            assertEquals(2, started)
            assertTrue(first.isCompleted)
            assertTrue(second.isCompleted)
            assertEquals(success, first.await())
            assertEquals(success, second.await())

            followUp.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `a throwing cycle does not stop the coordinator`() =
        runTest {
            var started = 0
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        started++
                        if (started == 1) error("boom") else success
                    },
                    scope = scope(),
                )

            val first = coordinator.request()
            // `Failed`, not `Success` with a failed push. A throw from inside the cycle does
            // not say which phase reached it, so the old shape claimed a push *and* a pull
            // failed — asserting work that may never have started. This test used to pin
            // that claim; what it is actually about is that the coordinator survives.
            val failed = assertIs<SyncOutcome.CouldNotStart>(first)
            assertEquals("boom", failed.error.message)

            advanceUntilIdle()
            val second = coordinator.request()
            assertIs<SyncOutcome.Completed>(second)
            assertEquals(2, started, "the second request never ran a cycle")
        }

    /**
     * The failure the cycle threw keeps its stack trace.
     *
     * The coordinator's fallback used to build `AppError.Unknown(e.message ?: "")`,
     * which dropped the cause — so every cycle failure reached the crash reporter as a
     * wrapper whose own stack ended inside the catch block, and a thrown `error("boom")`
     * arrived with the frames that would have said where it came from missing.
     */
    @Test
    fun `a failure from the cycle keeps the throwable that caused it`() =
        runTest {
            val thrown = IllegalStateException("database is closed")
            val coordinator =
                SyncCoordinator(
                    runCycle = { throw thrown },
                    scope = scope(),
                )

            val outcome = coordinator.request()

            val failed = assertIs<SyncOutcome.CouldNotStart>(outcome)
            assertIs<IllegalStateException>(failed.error.cause)
            assertEquals("database is closed", failed.error.original().message)
        }

    @Test
    fun `a waiter is released when the coordinator closes`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        gate.await()
                        success
                    },
                    scope = scope(),
                )

            val waiter = async { coordinator.request() }
            runCurrent()
            assertTrue(!waiter.isCompleted)

            coordinator.close()
            advanceUntilIdle()

            // Without the release, this suspends forever.
            assertIs<SyncOutcome.NothingToDo>(waiter.await())
        }

    /**
     * A cycle that finishes *after* the coordinator was closed must not strand a waiter.
     *
     * The close publishes the release sentinel on the completed-cycle counter, and the
     * in-flight cycle still bumps that counter when it finishes. If the bump is not
     * guarded, the counter moves past the sentinel and a waiter that has not yet looked
     * at it sees a value that is not "after" the one it is waiting for — and it waits
     * forever, in a coordinator that is already closed and will never run another cycle.
     *
     * The ordering is deterministic: the cycle's completion is queued first and the
     * close second, so the counter is bumped before the waiter reads it.
     */
    @Test
    fun `a waiter survives a cycle that completes after the coordinator closed`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        gate.await()
                        success
                    },
                    scope = scope(),
                )

            val waiter = async { coordinator.request() }
            runCurrent()
            assertTrue(!waiter.isCompleted)

            gate.complete(Unit)
            coordinator.close()
            advanceUntilIdle()

            // Without the release, this suspends forever: the cycle is over and the
            // coordinator is closed, so no further completion can arrive.
            assertIs<SyncOutcome.NothingToDo>(withTimeout(1_000) { waiter.await() })
        }
}
