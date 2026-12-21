package com.singularity.todo.test

import com.singularity.todo.test.helpers.InterruptProbe
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.platform.commons.JUnitException
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The retry classification of the Desktop harness (#3433).
 *
 * The suite had **two** retry layers and neither of them excluded a failure kind:
 * an interrupt, a cancellation and a fatal error were all retried like an ordinary
 * assertion failure. The JUnit extension was broken on top of that — it called
 * `invocation.proceed()` a second time, which JUnit forbids, so a failing desktop
 * test reported the framework's complaint instead of its own failure.
 *
 * This class runs the cases of [RetryCases] through a **real JUnit Platform run**
 * and looks at two things a test that catches the failure itself cannot see: how
 * many times the body ran, and the status JUnit reported.
 *
 * | Throwable                | Retried? | Bundle collected? |
 * |--------------------------|----------|-------------------|
 * | ordinary AssertionError  | yes      | yes               |
 * | InterruptedException     | no       | yes               |
 * | CancellationException    | no       | no                |
 * | fatal Error              | no       | no                |
 */
@Tag("slow")
@Tag("slow:compose")
@Tag("slow:load")
class DesktopRetryPolicyTest {
    @Test
    fun `an interrupt is not retried and keeps its bundle`() {
        val outcome = runCase("interrupt")

        assertEquals(1, outcome.executions, "the interrupt was retried")
        assertEquals(1, outcome.collectorCalls, "the interrupt lost its bundle")
        assertTrue(outcome.failed, "the interrupted test did not fail in JUnit")
        assertTrue(
            outcome.exception is InterruptedException,
            "the failure JUnit reported is not the test's own: " + outcome.exception,
        )
        assertEquals("the interrupt case", outcome.exception.message)

        assertEquals(
            false,
            outcome.interruptFlagDuringBundle,
            "the bundle ran with the interrupt flag set — every blocking call inside it would fail",
        )
        assertEquals(
            true,
            outcome.interruptFlagAtFailure,
            "the interrupt flag was not re-asserted before the failure was rethrown",
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the interrupt flag was left set for the next operation",
        )
    }

    @Test
    fun `a cancellation is not retried and produces no bundle`() {
        val outcome = runCase("cancellation")

        assertEquals(1, outcome.executions, "the cancellation was retried")
        assertEquals(
            0,
            outcome.collectorCalls,
            "the bundle was collected for a cancellation — the collector has to be called not at all",
        )
        assertTrue(outcome.failed, "the cancelled test did not fail in JUnit")
        assertTrue(
            outcome.exception is CancellationException,
            "the failure JUnit reported is not the test's own: " + outcome.exception,
        )
    }

    @Test
    fun `a fatal error is not retried and produces no bundle`() {
        val outcome = runCase("fatal")

        assertEquals(1, outcome.executions, "the fatal error was retried")
        assertEquals(
            0,
            outcome.collectorCalls,
            "the bundle was collected for a fatal error — the collector has to be called not at all",
        )
        assertTrue(outcome.failed, "the failed test did not fail in JUnit")
        assertTrue(
            outcome.exception is StackOverflowError,
            "the failure JUnit reported is not the test's own: " + outcome.exception,
        )
    }

    @Test
    fun `an ordinary failure keeps the retry policy`() {
        val outcome = runCase("ordinary")

        assertEquals(2, outcome.executions, "the ordinary failure was not retried")
        assertEquals(2, outcome.collectorCalls, "a failed attempt lost its bundle")
        assertTrue(outcome.failed, "the failed test did not fail in JUnit")
        assertTrue(
            outcome.exception is AssertionError,
            "the failure JUnit reported is not the test's own: " + outcome.exception,
        )
        assertEquals("the ordinary case", outcome.exception.message)
    }

    @Test
    fun `a failing desktop test reports its own failure and not a framework complaint`() {
        val outcome = runCase("ordinary")

        assertFalse(
            outcome.exception is JUnitException,
            "the failure JUnit reported is a framework complaint: " + outcome.exception,
        )
        assertEquals("the ordinary case", outcome.exception?.message)
    }

    @Test
    fun `an interrupt inside the diagnostics is not retried and does not break the teardown`() {
        val outcome = runCase("diagnostic-interrupt")

        assertEquals(
            1,
            outcome.executions,
            "the test was retried after the thread was interrupted inside the diagnostics",
        )
        assertEquals(1, outcome.collectorCalls, "the failed attempt lost its bundle")
        assertTrue(outcome.failed, "the failed test did not fail in JUnit")
        assertTrue(
            outcome.exception is AssertionError,
            "the failure JUnit reported is not the test's own: " + outcome.exception,
        )
        assertEquals(
            "the diagnostic interrupt case",
            outcome.exception?.message,
            "the diagnostics replaced the failure of the test",
        )
        assertTrue(
            outcome.artifactAfterInterruptRan,
            "the artifact after the interrupted one was not collected",
        )
        assertEquals(
            false,
            outcome.flagAfterBundle,
            "the diagnostics left the interrupt flag set — every blocking call after it fails",
        )
        assertEquals(
            false,
            outcome.flagAfterTeardown,
            "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                "InterruptedException instead of the failure of the test",
        )
        assertEquals(
            true,
            outcome.interruptFlagAtFailure,
            "the interrupt flag was not restored when the harness was left",
        )
    }

    @Test
    fun `an interrupted success is a failure and not a pass`() {
        val outcome = runCase("interrupted-success")

        assertEquals(
            1,
            outcome.executions,
            "the interrupted test was retried — the next attempt would start on a thread that was told to stop",
        )
        assertEquals(
            0,
            outcome.collectorCalls,
            "a bundle was collected for a test that did not fail",
        )
        assertTrue(
            outcome.failed,
            "the interrupted test was reported as a success — the interrupt is gone from the report",
        )
        assertTrue(
            outcome.exception is InterruptedException,
            "the failure JUnit reported is not the interrupt: " + outcome.exception,
        )
        assertEquals(
            "the test thread was interrupted",
            outcome.exception?.message,
            "the failure JUnit reported is not the interrupt of the harness: " + outcome.exception,
        )
        assertEquals(
            false,
            outcome.flagAfterTeardown,
            "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                "InterruptedException instead of the failure of the test",
        )
        assertEquals(
            true,
            outcome.interruptFlagAtFailure,
            "the interrupt flag was not restored when the harness was left",
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the interrupt flag was left set for the next operation",
        )
    }

    /**
     * Runs one case of [RetryCases] in a JUnit Platform run of its own.
     *
     * The run is in-process and on this thread: the harness reads its retry policy
     * from a system property, and the property has to be in place while the case
     * runs.
     */
    private fun runCase(case: String): CaseOutcome {
        RetryCases.reset()
        InterruptProbe.reset()

        val request =
            LauncherDiscoveryRequestBuilder
                .request()
                .selectors(DiscoverySelectors.selectMethod(RetryCases::class.java, methodNameOf(case)))
                .build()
        val listener = SummaryGeneratingListener()

        withSystemProperty("retry.maxAttempts", "2") {
            withSystemProperty(RetryCases.CASE_PROPERTY, case) {
                LauncherFactory.create().execute(request, listener)
            }
        }

        val summary = listener.summary
        return CaseOutcome(
            failed = summary.testsFailedCount > 0,
            exception = summary.failures.firstOrNull()?.exception,
            executions = RetryCases.executions.get(),
            collectorCalls = RetryCases.collectorCalls.get(),
            interruptFlagDuringBundle = RetryCases.interruptFlagDuringBundle,
            interruptFlagAtFailure = RetryCases.interruptFlagAtFailure,
            artifactAfterInterruptRan = RetryCases.artifactAfterInterruptRan,
            flagAfterBundle = InterruptProbe.flagAfterBundle,
            flagAfterTeardown = InterruptProbe.flagAfterTeardown,
        )
    }

    /** The name of the method of [RetryCases] that runs the case. */
    private fun methodNameOf(case: String): String =
        when (case) {
            "interrupt" -> "the interrupt case"
            "cancellation" -> "the cancellation case"
            "fatal" -> "the fatal case"
            "ordinary" -> "the ordinary case"
            "diagnostic-interrupt" -> "the diagnostic interrupt case"
            "interrupted-success" -> "the interrupted success case"
            else -> error("unknown retry case: $case")
        }

    /** Runs [block] with a system property in place, and puts the old value back. */
    private fun <T> withSystemProperty(
        key: String,
        value: String,
        block: () -> T,
    ): T {
        val previous = System.getProperty(key)
        System.setProperty(key, value)
        return try {
            block()
        } finally {
            if (previous == null) {
                System.clearProperty(key)
            } else {
                System.setProperty(key, previous)
            }
        }
    }

    /** What one case of [RetryCases] did and what JUnit made of it. */
    private data class CaseOutcome(
        val failed: Boolean,
        val exception: Throwable?,
        val executions: Int,
        val collectorCalls: Int,
        val interruptFlagDuringBundle: Boolean?,
        val interruptFlagAtFailure: Boolean?,
        val artifactAfterInterruptRan: Boolean,
        val flagAfterBundle: Boolean?,
        val flagAfterTeardown: Boolean?,
    )
}
