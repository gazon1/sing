package com.singularity.todo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Tag
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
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
    private companion object {
        /** A budget for every wait, in seconds. A wait that runs out is a failure, never a hang. */
        const val TIMEOUT_SECONDS = 30L
    }

    private fun startedGraph() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        startKoin { modules(module { single { "a graph" } }) }
    }

    @Test
    fun `a failing delivery still closes the graph and the scope, and keeps its own error`() {
        startedGraph()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val failure = IllegalStateException("the delivery could not show the notification")

        val thrown = AtomicReference<Throwable?>(null)
        val finished = CountDownLatch(1)
        val runner = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            runner.launch {
                try {
                    withFireResources(scope) { throw failure }
                } catch (error: Throwable) {
                    thrown.set(error)
                } finally {
                    finished.countDown()
                }
            }

            assertTrue(
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the delivery never finished, so nothing about its closing was observed",
            )
            assertSame(
                failure,
                thrown.get(),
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
        } finally {
            runner.cancel()
        }
    }

    @Test
    fun `a successful delivery closes the graph and the scope too`() {
        startedGraph()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val outcome = AtomicReference<String?>(null)
        val finished = CountDownLatch(1)
        val runner = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            runner.launch {
                outcome.set(withFireResources(scope) { "delivered" })
                finished.countDown()
            }

            assertTrue(
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "the delivery never finished, so nothing about its closing was observed",
            )
            assertEquals("delivered", outcome.get())
            assertTrue(scope.coroutineContext[Job]!!.isCancelled)
            assertNull(GlobalContext.getOrNull())
        } finally {
            runner.cancel()
        }
    }
}
