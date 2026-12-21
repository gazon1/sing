package com.singularity.todo.update

import android.app.Activity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock

/**
 * The Activity that hosts the Play update dialog.
 *
 * The defect these tests cover is a lifetime defect: the check of the update
 * suspends, and the Activity that was read before the suspension was still
 * held when Play answered — so a rotation in between offered the flow on an
 * Activity that was already gone.
 *
 * The Activity is a fake of the framework's own class: `isFinishing` and
 * `isDestroyed` are what the host reads, and they are overridden here so
 * that the death of the Activity can be staged without a device.
 *
 * The scheduler is the test's own — see [hostTest].
 */
@Tag("fast")
@ResourceLock(MAIN_DISPATCHER_LOCK)
class ActivityPlayUpdateHostTest {
    @Test
    fun `a live Activity hosts the flow the check found`() =
        hostTest {
            val operations = FakeFlowOperations(updateAvailable = true)
            val host = ActivityPlayUpdateHost(FakeActivity(), operations)

            val result = host.startUpdateFlow()

            assertEquals(PlayUpdateFlowResult.Accepted, result)
            assertEquals(1, operations.startedFlows)
        }

    @Test
    fun `an Activity destroyed while Play answers does not host the flow`() =
        hostTest {
            val checked = CompletableDeferred<Boolean>()
            val operations = FakeFlowOperations(updateAvailable = true, checked = checked)
            val activity = FakeActivity()
            val host = ActivityPlayUpdateHost(activity, operations)

            val offer = async { host.startUpdateFlow() }
            runCurrent()

            // The Activity dies while the check is still in flight.
            activity.die()
            checked.complete(true)

            assertEquals(PlayUpdateFlowResult.Failed, offer.await())
            assertEquals(0, operations.startedFlows)
        }

    @Test
    fun `a check that found nothing does not host the flow`() =
        hostTest {
            val operations = FakeFlowOperations(updateAvailable = false)
            val host = ActivityPlayUpdateHost(FakeActivity(), operations)

            val result = host.startUpdateFlow()

            assertEquals(PlayUpdateFlowResult.Failed, result)
            assertEquals(0, operations.startedFlows)
        }

    // ── The fakes ─────────────────────────────────────────────────────────────

    /**
     * The Play operations, answered by the test.
     *
     * [checked] holds the check open: the test completes it when the Activity
     * is in the state it wants the flow to be started in.
     */
    private class FakeFlowOperations(
        private val updateAvailable: Boolean,
        private val checked: CompletableDeferred<Boolean>? = null,
    ) : PlayUpdateFlowOperations {
        var startedFlows = 0
            private set

        override suspend fun hasFlexibleUpdate(): Boolean = checked?.await() ?: updateAvailable

        override suspend fun startFlow(activity: Activity): Int {
            startedFlows++
            return Activity.RESULT_OK
        }
    }

    /**
     * An Activity that can die.
     *
     * The two methods are what the host reads; the rest of the framework's
     * Activity is a stub in a JVM unit test, and the host reads nothing else.
     */
    private class FakeActivity : Activity() {
        private var dead = false

        fun die() {
            dead = true
        }

        override fun isFinishing(): Boolean = dead

        override fun isDestroyed(): Boolean = dead
    }

    /**
     * The test runs on a scheduler of its own.
     *
     * `runTest` without a context takes the scheduler of the mocked
     * `Dispatchers.Main`, and two classes that mock it run at the same time
     * — the queue of one test can then be run by the other thread, and the
     * assertion sees an offer that has not happened yet.
     */
    private fun hostTest(body: suspend TestScope.() -> Unit) {
        val scheduler = TestCoroutineScheduler()
        runTest(StandardTestDispatcher(scheduler)) { body() }
    }
}
