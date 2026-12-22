package com.singularity.todo.test

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.Artifact
import com.singularity.todo.test.helpers.FailureBundle
import com.singularity.todo.test.helpers.FailureBundleCollector
import com.singularity.todo.test.helpers.runDesktopAppTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * The bodies the retry policy is tested on (#3433).
 *
 * These are **not** part of the suite: they are executed by an in-process JUnit
 * Platform run from [DesktopRetryPolicyTest], which needs the *final JUnit status*
 * of a failing test — a thing a test that catches the failure itself cannot see.
 *
 * The class is deliberately untagged, and its file is deliberately not named
 * `*Test.kt`: the suite's tag filter would otherwise select it, and the bodies
 * below are supposed to fail. [assumeTrue] is the second line of defence — in a
 * run that selects everything (`-Ptest.tags=all`), the cases that are not the one
 * under test are aborted instead of failed.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("retry-fixture")
class RetryCases {
    companion object {
        /** The property that names the case the in-process run executes. */
        const val CASE_PROPERTY = "singularity.test.retry.case"

        /** How many times a body ran. */
        val executions = AtomicInteger()

        /** How many times the failure bundle was collected. */
        val collectorCalls = AtomicInteger()

        /** The interrupt flag as the bundle saw it. */
        @Volatile
        var interruptFlagDuringBundle: Boolean? = null

        /** The interrupt flag as the failure saw it, on its way out. */
        @Volatile
        var interruptFlagAtFailure: Boolean? = null

        /** Whether the artifact after the interrupted one was collected. */
        @Volatile
        var artifactAfterInterruptRan: Boolean = false

        /**
         * The size of the test window.
         *
         * Every case mounts the whole application and fails on purpose, and every
         * failure writes a screenshot of the window twice.
         */
        const val TEST_WINDOW_WIDTH = 320
        const val TEST_WINDOW_HEIGHT = 240

        const val THE_INTERRUPT = "the interrupt case"
        const val THE_CANCELLATION = "the cancellation case"
        const val THE_FATAL = "the fatal case"
        const val THE_ORDINARY = "the ordinary case"
        const val THE_DIAGNOSTIC_INTERRUPT = "the diagnostic interrupt case"

        /** Puts the counters back to zero before a case runs. */
        fun reset() {
            executions.set(0)
            collectorCalls.set(0)
            interruptFlagDuringBundle = null
            interruptFlagAtFailure = null
            artifactAfterInterruptRan = false
        }
    }

    /**
     * The collector of the cases.
     *
     * It counts its own calls — the policy has to be able to *not* call it at all —
     * and it notes the interrupt flag as it found it: the harness clears the flag
     * before the bundle work, because the bundle interrupts this thread itself.
     */
    private val countingCollector =
        FailureBundleCollector { dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
            collectorCalls.incrementAndGet()
            interruptFlagDuringBundle = Thread.currentThread().isInterrupted
            FailureBundle.capture(dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag)
        }

    /**
     * A collector whose *first* artifact is interrupted.
     *
     * The interrupt happens inside the diagnostics: the test itself failed with
     * an ordinary error, and the bundle is where the thread was interrupted.
     * The artifact after it has to be collected anyway — the collection clears
     * the flag instead of setting it.
     */
    private val interruptingCollector =
        FailureBundleCollector { dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
            collectorCalls.incrementAndGet()
            FailureBundle.capture(
                dirs = dirs,
                testInstance = testInstance,
                app = app,
                attempt = attempt,
                kermitBuffer = kermitBuffer,
                steps = steps,
                highlightTag = highlightTag,
                artifacts =
                    listOf(
                        Artifact("interrupted.txt") { throw InterruptedException(THE_DIAGNOSTIC_INTERRUPT) },
                        Artifact("after.txt") { artifactAfterInterruptRan = true },
                    ),
            )
        }

    @Test
    fun `the interrupt case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "interrupt", "not the case under test")
        try {
            runDesktopAppTest(
                width = TEST_WINDOW_WIDTH,
                height = TEST_WINDOW_HEIGHT,
                bundleCollector = countingCollector,
            ) {
                executions.incrementAndGet()
                throw InterruptedException(THE_INTERRUPT)
            }
        } catch (t: InterruptedException) {
            interruptFlagAtFailure = Thread.currentThread().isInterrupted
            // The interrupt is handled here: the flag is cleared so the next
            // operation on this thread is not failed by it. The harness handed the
            // flag back, and this is where the caller takes it over.
            Thread.interrupted()
            throw t
        }
    }

    @Test
    fun `the cancellation case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "cancellation", "not the case under test")
        runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT, bundleCollector = countingCollector) {
            executions.incrementAndGet()
            throw kotlinx.coroutines.CancellationException(THE_CANCELLATION)
        }
    }

    @Test
    fun `the fatal case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "fatal", "not the case under test")
        runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT, bundleCollector = countingCollector) {
            executions.incrementAndGet()
            throw StackOverflowError(THE_FATAL)
        }
    }

    @Test
    fun `the ordinary case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "ordinary", "not the case under test")
        runDesktopAppTest(width = TEST_WINDOW_WIDTH, height = TEST_WINDOW_HEIGHT, bundleCollector = countingCollector) {
            executions.incrementAndGet()
            throw AssertionError(THE_ORDINARY)
        }
    }

    @Test
    fun `the diagnostic interrupt case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "diagnostic-interrupt", "not the case under test")
        try {
            runDesktopAppTest(
                width = TEST_WINDOW_WIDTH,
                height = TEST_WINDOW_HEIGHT,
                bundleCollector = interruptingCollector,
            ) {
                executions.incrementAndGet()
                throw AssertionError(THE_DIAGNOSTIC_INTERRUPT)
            }
        } catch (t: Throwable) {
            interruptFlagAtFailure = Thread.currentThread().isInterrupted
            // The interrupt is handled here: the flag is cleared so the next
            // operation on this thread is not failed by it. The harness handed
            // the flag back, and this is where the caller takes it over.
            Thread.interrupted()
            throw t
        }
    }

    /**
     * The body succeeds, and the thread is interrupted on its way out.
     *
     * The interrupt is not a failure of the body — the body passed. It is a
     * failure of the *run*: the thread was told to stop, and a test that
     * reports itself as passed while its thread is interrupted hides the
     * interrupt from the report altogether.
     */
    @Test
    fun `the interrupted success case`() {
        assumeTrue(System.getProperty(CASE_PROPERTY) == "interrupted-success", "not the case under test")
        try {
            runDesktopAppTest(
                width = TEST_WINDOW_WIDTH,
                height = TEST_WINDOW_HEIGHT,
                bundleCollector = countingCollector,
            ) {
                executions.incrementAndGet()
                // The body passes. The thread is interrupted on its way out of
                // it — by the test itself, here, but the harness cannot tell
                // the difference and must not have to.
                Thread.currentThread().interrupt()
            }
        } catch (t: Throwable) {
            interruptFlagAtFailure = Thread.currentThread().isInterrupted
            // The interrupt is handled here: the flag is cleared so the next
            // operation on this thread is not failed by it. The harness handed
            // the flag back, and this is where the caller takes it over.
            Thread.interrupted()
            throw t
        }
    }
}
