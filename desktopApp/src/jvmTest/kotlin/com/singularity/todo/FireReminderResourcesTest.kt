package com.singularity.todo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The `fire-reminder` process closes what it opened — on the failing path too.
 *
 * ## What the process opens, and who closes it
 *
 * A fire opens two things: the Koin graph, which owns the database connection, and a
 * background scope, which owns threads. The delivery can fail in several ways — the
 * profile cannot be resolved, the database cannot be opened, the notifier throws — and a
 * cleanup that only runs on the happy path leaves both open on every one of them. The
 * process then exits with the failure unwinding through `main`, so systemd still sees a
 * failed unit, but the resources were closed by the JVM rather than by the code that
 * opened them.
 *
 * The second half of the contract is the error itself: the delivery's failure is the fact
 * that has to reach systemd, so a failure while closing must not take its place. It is
 * attached to it instead.
 *
 * ## Why the test is deterministic
 *
 * `withFireResources` is a plain suspend function: it runs to completion on the calling
 * thread and closes what it opened on the way out. There is nothing to wait for, so the
 * test does not start a coroutine on another dispatcher and does not wait for it either —
 * a `CountDownLatch` with a thirty-second budget, a background scope and an
 * `AtomicReference` made the result of a plain function depend on the scheduling of the
 * machine and turned a slow host into a red test.
 *
 * The graph is global state, and that is the other half of the determinism: this test
 * starts a graph, and it closes exactly the graph it started. A graph left open by
 * another test is reported instead of closed — the delivery closes the global graph, so
 * closing a graph that belongs to someone else would be a side effect of a test about
 * something else.
 */
@Tag("fast")
class FireReminderResourcesTest {
    /**
     * Whether the global graph is the one this test started.
     *
     * The flag is what keeps the cleanup honest: a graph that another test started is
     * never stopped by this one, not even when an assertion fails.
     */
    private var ownsGlobalGraph = false

    /**
     * The global context is per-JVM state, and every test in this module shares it.
     *
     * A graph left open by another test would be closed by this test's delivery — the
     * closing is of the global graph, because that is what the fire process opens — so
     * the precondition is checked rather than assumed.
     */
    @BeforeEach
    fun `no other test left a graph open`() {
        assertNull(
            GlobalContext.getOrNull(),
            "another test left a Koin graph open; this test would close a graph it does not own",
        )
    }

    /**
     * Closes the graph this test started, on every path.
     *
     * The delivery closes the graph itself, so this only covers the paths where the
     * delivery never got that far — an assertion that failed before the call, for
     * instance. A graph this test did not start is left alone.
     */
    @AfterEach
    fun `close the graph this test started`() {
        if (ownsGlobalGraph) {
            ownsGlobalGraph = false
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    /** Starts the global graph this test owns. */
    private fun startOwnGraph() {
        startKoin { modules(module { single { "a graph" } }) }
        ownsGlobalGraph = true
    }

    @Test
    fun `a failing delivery still closes the graph and the scope, and keeps its own error`() =
        runTest {
            startOwnGraph()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val failure = IllegalStateException("the delivery could not show the notification")

            val thrown =
                assertFailsWith<IllegalStateException> {
                    withFireResources(scope) { throw failure }
                }

            assertSame(
                failure,
                thrown,
                "the delivery's own failure is the one that has to reach systemd; a failure " +
                    "while closing must not replace it",
            )
            assertTrue(
                scope.coroutineContext[Job]!!.isCancelled,
                "the background scope was left running by a delivery that failed",
            )
            assertNull(
                GlobalContext.getOrNull(),
                "the Koin graph was left open by a delivery that failed",
            )
        }

    @Test
    fun `a successful delivery closes the graph and the scope too`() =
        runTest {
            startOwnGraph()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            val outcome = withFireResources(scope) { "delivered" }

            assertEquals("delivered", outcome)
            assertTrue(
                scope.coroutineContext[Job]!!.isCancelled,
                "the background scope was left running by a delivery that succeeded",
            )
            assertNull(
                GlobalContext.getOrNull(),
                "the Koin graph was left open by a delivery that succeeded",
            )
        }
}
