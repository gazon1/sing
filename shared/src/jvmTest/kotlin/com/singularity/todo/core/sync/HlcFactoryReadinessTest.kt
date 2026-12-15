package com.singularity.todo.core.sync

import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A clock that is not loaded yet is waited for, not failed on.
 *
 * The factory loads its node id and its stored clock in the background when it
 * is constructed, and the minters read them without waiting - they are plain
 * functions, callable from any thread. A caller that reached a minter before the
 * load was done used to get `IllegalStateException("This job has not completed
 * yet")`: a race between the process starting and the first clock being minted,
 * dressed as if it were a defect in the caller.
 *
 * It was not a cosmetic failure. A pull on a freshly started instance merged the
 * remote clock before the stored clock was loaded, the merge threw, the pull
 * failed - and the event it was carrying was never applied, so the row it
 * belonged to never arrived. The desktop carrier that proves a change reaches
 * the other instance failed on about one round in twenty for that reason alone.
 *
 * So the suspending callers wait for readiness, and the failure a non-suspending
 * caller gets says what was missing.
 */
@Tag("fast")
class HlcFactoryReadinessTest {
    /**
     * A scope of the test's own, so the factory's loads really are in flight
     * while the test looks at them - and die with the test.
     */
    private fun TestScope.newScope() = testScope(backgroundScope)

    /** A node id that takes its time, and says when it started. */
    private class SlowNodeStore(
        private val gate: CompletableDeferred<String>,
        private val entered: CompletableDeferred<Unit>,
    ) : DeviceIdProvider {
        override suspend fun getOrInitDeviceId(): String {
            entered.complete(Unit)
            return gate.await()
        }
    }

    @Test
    fun `the readiness waits for the load instead of failing on it`() =
        runTest {
            val gate = CompletableDeferred<String>()
            val entered = CompletableDeferred<Unit>()
            val scope = newScope()
            val factory =
                HlcFactory(
                    deviceIdProvider = SlowNodeStore(gate, entered),
                    clock = MutableClock(),
                    scope = scope,
                )

            val ready = async { factory.awaitReady() }
            entered.await()
            assertFalse(ready.isCompleted, "the readiness waits while the load is in flight")

            gate.complete("test-node")
            ready.await()

            val merged = factory.tock(Hlc.zero("remote"))
            assertEquals("test-node", merged.node, "the merged clock carries the node id that was loaded")
            scope.close()
        }

    @Test
    fun `a merge before the clock is loaded says what was missing`() =
        runTest {
            val gate = CompletableDeferred<String>()
            val entered = CompletableDeferred<Unit>()
            val scope = newScope()
            val factory =
                HlcFactory(
                    deviceIdProvider = SlowNodeStore(gate, entered),
                    clock = MutableClock(),
                    scope = scope,
                )

            entered.await()
            val thrown = assertFailsWith<IllegalStateException> { factory.tick() }

            assertTrue(
                thrown.message?.contains("not loaded yet") == true,
                "the failure must name what was missing: ${thrown.message}",
            )
            assertFalse(
                thrown.message?.contains("This job has not completed yet") == true,
                "the failure must not be the deferred's own complaint: ${thrown.message}",
            )
            gate.complete("test-node")
            scope.close()
        }

    @Test
    fun `a node id that cannot be read fails the readiness with its own cause`() =
        runTest {
            val cause = IllegalStateException("keystore unreadable")
            val scope = newScope()
            val factory =
                HlcFactory(
                    deviceIdProvider =
                        object : DeviceIdProvider {
                            override suspend fun getOrInitDeviceId(): String = throw cause
                        },
                    clock = MutableClock(),
                    scope = scope,
                )

            val thrown = assertFailsWith<Exception> { factory.awaitReady() }

            assertTrue(
                thrown === cause || thrown.cause === cause,
                "the original cause has to survive; got ${thrown::class.simpleName}: ${thrown.message}",
            )
            scope.close()
        }
}
