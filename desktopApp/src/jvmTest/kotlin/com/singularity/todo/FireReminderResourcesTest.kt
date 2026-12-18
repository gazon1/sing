package com.singularity.todo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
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
 */
@Tag("fast")
class FireReminderResourcesTest {
    private fun startedGraph() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin { modules(module { single { "a graph" } }) }
    }

    @Test
    fun `a failing delivery still closes the graph and the scope, and keeps its own error`() =
        runBlocking {
            startedGraph()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
        runBlocking {
            startedGraph()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            val outcome = withFireResources(scope) { "delivered" }

            assertEquals("delivered", outcome)
            assertTrue(scope.coroutineContext[Job]!!.isCancelled)
            assertNull(GlobalContext.getOrNull())
        }
}
