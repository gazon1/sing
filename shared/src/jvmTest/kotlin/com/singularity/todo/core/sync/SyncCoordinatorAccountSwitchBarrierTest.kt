@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The account-switch barrier of [SyncCoordinator].
 *
 * ## The race this closes
 *
 * A request that arrives while a cycle is running leaves a follow-up behind it, and
 * the requester is answered with the cycle that was already running. So a caller that
 * asked for a cycle and then went on to erase the account it was signed in to had not
 * waited for the work: the follow-up was still queued, and it ran while — or after —
 * the erase. A cycle that runs after the erase reads the incarnation the erase has
 * just rotated, so the guard that rejects work captured before the erase does not
 * reject it, and the departing account's documents come back.
 *
 * These tests drive the real coordinator, with the same gates the coalescing suite
 * uses: a cycle is held on a [CompletableDeferred] rather than on a timer, so the order
 * of the events is the order the test wrote down and not the order the machine
 * happened to reach.
 */
@Tag("fast")
class SyncCoordinatorAccountSwitchBarrierTest {
    private val success =
        SyncOutcome.Completed(
            push = Result.success(PushSummary(0, 0, 0)),
            pull = Result.success(PullSummary(0, 0, 0)),
        )

    private fun TestScope.scope(): AutoCloseableCoroutineScope =
        AutoCloseableCoroutineScope(StandardTestDispatcher(testScheduler))

    @Test
    fun `the barrier waits for the cycle that is already running`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var started = 0
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        started++
                        if (started == 1) gate.await()
                        success
                    },
                    scope = scope(),
                )

            val background = async { coordinator.request() }
            runCurrent()
            assertEquals(1, started, "the background cycle did not start")

            var barrierEntered = false
            val barrier =
                async {
                    coordinator.withExclusiveCycle { delivery ->
                        barrierEntered = true
                        delivery
                    }
                }
            runCurrent()
            assertTrue(!barrierEntered, "the barrier ran while a cycle was in flight")

            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(barrierEntered, "the barrier never ran")
            assertEquals(2, started, "the barrier did not run a cycle of its own")
            assertIs<SyncOutcome.Completed>(background.await())
            assertIs<SyncOutcome.Completed>(barrier.await())
        }

    @Test
    fun `a request made during a cycle is served by the barrier's own cycle`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var started = 0
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        started++
                        if (started == 1) gate.await()
                        success
                    },
                    scope = scope(),
                )

            val background = async { coordinator.request() }
            runCurrent()
            // A request lands mid-cycle: the conflated channel retains one follow-up,
            // and the caller is answered by the cycle that was already running.
            val during = async { coordinator.request() }
            runCurrent()
            assertTrue(!during.isCompleted, "the mid-cycle request was answered early")

            val barrier = async { coordinator.withExclusiveCycle { it } }
            runCurrent()

            gate.complete(Unit)
            advanceUntilIdle()

            // Two cycles: the one that was running and the barrier's own. The
            // follow-up is served by the barrier's cycle — a cycle of its own would
            // run under a session that no longer exists.
            assertEquals(2, started, "the follow-up ran a cycle of its own")
            assertTrue(during.isCompleted, "the request that was waiting was never released")
            assertIs<SyncOutcome.Completed>(background.await())
            assertIs<SyncOutcome.Completed>(during.await())
            assertIs<SyncOutcome.Completed>(barrier.await())
        }

    @Test
    fun `no cycle starts while the barrier is held`() =
        runTest {
            var started = 0
            val coordinator =
                SyncCoordinator(runCycle = {
                    started++
                    success
                }, scope = scope())
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val barrier =
                async {
                    coordinator.withExclusiveCycle {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            runCurrent()
            entered.await()

            // A request from another caller arrives while the barrier is held.
            val request = async { coordinator.request() }
            runCurrent()
            assertTrue(!request.isCompleted, "a request was answered while the barrier was held")
            assertEquals(1, started, "a cycle ran while the barrier was held")

            release.complete(Unit)
            advanceUntilIdle()

            assertTrue(request.isCompleted, "the request was never released")
            assertEquals(2, started, "the cycle that was held back never ran")
            barrier.await()
        }

    @Test
    fun `a failed operation releases the barrier`() =
        runTest {
            val coordinator = SyncCoordinator(runCycle = { success }, scope = scope())

            assertFailsWith<IllegalStateException> {
                coordinator.withExclusiveCycle { throw IllegalStateException("the erase failed") }
            }

            // The barrier is not a one-way door: sync works again afterwards.
            assertIs<SyncOutcome.Completed>(coordinator.request())
        }

    @Test
    fun `a cancelled operation releases the barrier and keeps the cancellation`() =
        runTest {
            val coordinator = SyncCoordinator(runCycle = { success }, scope = scope())
            val entered = CompletableDeferred<Unit>()

            val barrier =
                async {
                    coordinator.withExclusiveCycle {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            runCurrent()
            entered.await()

            barrier.cancel()
            advanceUntilIdle()
            assertTrue(barrier.isCancelled, "the cancellation was swallowed")

            // The barrier did not stay locked on the way out.
            assertIs<SyncOutcome.Completed>(coordinator.request())
        }

    /**
     * A switch that is cancelled stops its own cycle and leaves the coordinator usable.
     *
     * The cycle that was cancelled with it must not go on running: a cycle that is
     * still running while the account is erased is the very race the barrier exists to
     * close. And the barrier must not stay locked on the way out.
     */
    @Test
    fun `a cancelled switch stops its own cycle and leaves the coordinator usable`() =
        runTest {
            val delivery = CompletableDeferred<Unit>()
            var started = 0
            val coordinator =
                SyncCoordinator(
                    runCycle = {
                        started++
                        if (started == 1) delivery.await()
                        success
                    },
                    scope = scope(),
                )

            val barrier = async { coordinator.withExclusiveCycle { it } }
            runCurrent()
            assertEquals(1, started, "the switch did not start its own cycle")

            barrier.cancel()
            advanceUntilIdle()
            assertTrue(barrier.isCancelled, "the cancellation was swallowed")

            // The barrier is not a one-way door: sync works again afterwards.
            assertIs<SyncOutcome.Completed>(coordinator.request())
        }
}
