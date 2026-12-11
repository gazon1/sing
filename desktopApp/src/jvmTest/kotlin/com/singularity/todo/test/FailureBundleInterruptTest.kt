package com.singularity.todo.test

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.test.helpers.Artifact
import com.singularity.todo.test.helpers.DiagnosticsDirs
import com.singularity.todo.test.helpers.FailureBundle
import com.singularity.todo.test.helpers.FailureBundleCollector
import com.singularity.todo.test.helpers.InterruptProbe
import com.singularity.todo.test.helpers.runDesktopAppTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An interrupt that happens *inside* the diagnostics (#3432).
 *
 * The collection used to put the interrupt flag back on inside itself, and
 * everything that followed — the rest of the artifacts, the summary of the
 * steps, the semantics tree, the Allure attachments, and the teardown of the
 * Compose framework — then ran with the flag set. A teardown that runs with an
 * interrupt flag set makes the framework report its own InterruptedException
 * instead of the failure the test raised.
 *
 * So the collection *reports* the interrupt instead of acting on it: the flag
 * stays off while the diagnostics run, the harness puts it back after the
 * teardown, and the test is not retried — the thread was interrupted, and the
 * next attempt would start on a thread that is still coming out of it.
 *
 * The failure of the test stays the failure of the test: the interrupted
 * artifact rides along as a suppressed exception.
 *
 * The same policy holds on the other two paths of the harness: an interrupt
 * in the *post-body* diagnostics (the ones that run after a passing body) must
 * not report the test as passed, and an interrupt that arrives *between* two
 * attempts must end the retry loop instead of being cleared away at the
 * boundary.
 */
@Tag("slow")
@Tag("slow:compose")
@OptIn(ExperimentalTestApi::class)
class FailureBundleInterruptTest {
    @Test
    fun `an interrupt in the diagnostics keeps the failure, the teardown and the retry policy`() {
        assertInterruptScenario(InterruptKind.THREAD)
    }

    @Test
    fun `a closed-by-interrupt in the diagnostics keeps the failure, the teardown and the retry policy`() {
        assertInterruptScenario(InterruptKind.CLOSED_BY_IO)
    }

    @Test
    fun `an interrupt in the preparation of the directory keeps the failure, the teardown and the retry policy`() {
        InterruptProbe.reset()
        val executions = AtomicInteger()

        val failure =
            assertFailsWith<AssertionError> {
                withSystemProperty("retry.maxAttempts", "2") {
                    runDesktopAppTest(
                        width = TEST_WINDOW_WIDTH,
                        height = TEST_WINDOW_HEIGHT,
                        bundleCollector = interruptedPreparationCollector(),
                    ) {
                        executions.incrementAndGet()
                        throw AssertionError(THE_ORIGINAL_FAILURE)
                    }
                }
            }

        try {
            assertEquals(
                THE_ORIGINAL_FAILURE,
                failure.message,
                "the diagnostics replaced the failure of the test",
            )
            assertEquals(
                1,
                executions.get(),
                "the test was retried after the thread was interrupted inside the preparation of the directory",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterBundle,
                "the preparation left the interrupt flag set",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterTeardown,
                "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                    "InterruptedException instead of the failure of the test",
            )
            assertTrue(
                Thread.currentThread().isInterrupted,
                "the interrupt flag was not restored when the harness was left: the failure carries the interrupt, " +
                    "and the flag has to come back with it",
            )

            // The failed preparation is reported, not thrown: the failure of the
            // test keeps its own type and message.
            val reported = failure.suppressed.filter { it.message?.contains("attempt directory") == true }
            assertTrue(
                reported.isNotEmpty(),
                "the failed preparation was not reported: " +
                    failure.suppressed.joinToString { it.message.orEmpty() },
            )
            assertTrue(
                reported.any { it.cause is ClosedByInterruptException },
                "the reported preparation carried no cause: " + reported.joinToString { it.toString() },
            )
        } finally {
            // The flag the harness handed back is cleared here: the next test
            // on this thread must not start with it set.
            Thread.interrupted()
        }
    }

    /**
     * The scenario of an interrupt inside the diagnostics, once per kind of interrupt.
     *
     * The two kinds are the same event seen from two sides: the thread was
     * interrupted, and the blocking operation that was waiting woke up and said
     * so. The second one is the harder case — the interrupt flag can still be
     * set when it arrives, so catching it is not the same as handling it.
     */
    private fun assertInterruptScenario(kind: InterruptKind) {
        InterruptProbe.reset()
        val executions = AtomicInteger()
        val secondArtifactRan = AtomicBoolean(false)
        val flagDuringSecondArtifact = AtomicBoolean(true)

        val failure =
            assertFailsWith<AssertionError> {
                withSystemProperty("retry.maxAttempts", "2") {
                    runDesktopAppTest(
                        width = TEST_WINDOW_WIDTH,
                        height = TEST_WINDOW_HEIGHT,
                        bundleCollector = interruptingCollector(kind, secondArtifactRan, flagDuringSecondArtifact),
                    ) {
                        executions.incrementAndGet()
                        throw AssertionError(THE_ORIGINAL_FAILURE)
                    }
                }
            }

        try {
            assertEquals(
                THE_ORIGINAL_FAILURE,
                failure.message,
                "the diagnostics replaced the failure of the test",
            )
            assertEquals(
                1,
                executions.get(),
                "the test was retried after the thread was interrupted inside the diagnostics",
            )
            assertTrue(
                secondArtifactRan.get(),
                "the artifact after the interrupted one was not collected",
            )
            assertFalse(
                flagDuringSecondArtifact.get(),
                "the remaining diagnostics ran with the interrupt flag set — every blocking call inside them fails",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterBundle,
                "the diagnostics left the interrupt flag set",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterTeardown,
                "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                    "InterruptedException instead of the failure of the test",
            )

            // The failed artifact is reported, not thrown: the failure of the
            // test keeps its own type and message.
            val reported = failure.suppressed.filter { it.message?.contains(THE_INTERRUPTED_ARTIFACT) == true }
            assertTrue(
                reported.isNotEmpty(),
                "the interrupted artifact was not reported: " +
                    failure.suppressed.joinToString { it.message.orEmpty() },
            )
            assertTrue(
                reported.any { kind.matches(it.cause) },
                "the reported artifact carried no cause: " + reported.joinToString { it.toString() },
            )
        } finally {
            // The flag the harness handed back is cleared here: the next test
            // on this thread must not start with it set.
            Thread.interrupted()
        }
    }

    @Test
    fun `the interrupt flag is back when the harness is left`() {
        InterruptProbe.reset()

        val failure =
            assertFailsWith<AssertionError> {
                runDesktopAppTest(
                    width = TEST_WINDOW_WIDTH,
                    height = TEST_WINDOW_HEIGHT,
                    bundleCollector =
                        interruptingCollector(
                            InterruptKind.THREAD,
                            AtomicBoolean(false),
                            AtomicBoolean(true),
                        ),
                ) {
                    throw AssertionError(THE_ORIGINAL_FAILURE)
                }
            }

        try {
            assertEquals(THE_ORIGINAL_FAILURE, failure.message, "the failure of the test was replaced")
            assertTrue(
                Thread.currentThread().isInterrupted,
                "the interrupt flag was not restored when the harness was left: the failure carries the " +
                    "interrupt, and the flag has to come back with it",
            )
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `an interrupt in the post-body diagnostics does not turn the test into a passed one`() {
        InterruptProbe.reset()
        val executions = AtomicInteger()

        val failure =
            assertFailsWith<ClosedByInterruptException> {
                withSystemProperty("retry.maxAttempts", "2") {
                    withSystemProperty("singularity.test.steps", "true") {
                        runDesktopAppTest(
                            width = TEST_WINDOW_WIDTH,
                            height = TEST_WINDOW_HEIGHT,
                            dirsFactory = { name -> interruptedDirs(name) },
                        ) {
                            executions.incrementAndGet()
                        }
                    }
                }
            }

        try {
            assertEquals(
                1,
                executions.get(),
                "the test was retried after the thread was interrupted inside the post-body diagnostics",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterBundle,
                "the post-body diagnostics left the interrupt flag set",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterTeardown,
                "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                    "InterruptedException instead of the failure of the test",
            )
            assertTrue(
                Thread.currentThread().isInterrupted,
                "the interrupt flag was not restored when the harness was left: the failure carries the interrupt, " +
                    "and the flag has to come back with it",
            )
        } finally {
            // The flag the harness handed back is cleared here: the next test
            // on this thread must not start with it set.
            Thread.interrupted()
        }
    }

    @Test
    fun `an ordinary failure in the post-body diagnostics does not fail a passing test`() {
        val executions = AtomicInteger()

        withSystemProperty("singularity.test.steps", "true") {
            runDesktopAppTest(
                width = TEST_WINDOW_WIDTH,
                height = TEST_WINDOW_HEIGHT,
                dirsFactory = { name -> unwritableDirs(name) },
            ) {
                executions.incrementAndGet()
            }
        }

        assertEquals(1, executions.get(), "the test ran more than once")
    }

    @Test
    fun `an interrupt between the attempts ends the retry loop`() {
        InterruptProbe.reset()
        val executions = AtomicInteger()

        val failure =
            assertFailsWith<AssertionError> {
                withSystemProperty("retry.maxAttempts", "2") {
                    runDesktopAppTest(
                        width = TEST_WINDOW_WIDTH,
                        height = TEST_WINDOW_HEIGHT,
                        beforeRetry = { Thread.currentThread().interrupt() },
                    ) {
                        executions.incrementAndGet()
                        throw AssertionError(THE_ORIGINAL_FAILURE)
                    }
                }
            }

        try {
            assertEquals(
                THE_ORIGINAL_FAILURE,
                failure.message,
                "the interrupt replaced the failure of the test",
            )
            assertEquals(
                1,
                executions.get(),
                "the test was retried after the thread was interrupted between the attempts",
            )
            assertEquals(
                false,
                InterruptProbe.flagAfterTeardown,
                "the Compose teardown ran with the interrupt flag set — the framework reports its own " +
                    "InterruptedException instead of the failure of the test",
            )
            assertTrue(
                Thread.currentThread().isInterrupted,
                "the interrupt flag was not restored when the harness was left: the failure carries the interrupt, " +
                    "and the flag has to come back with it",
            )
        } finally {
            // The flag the harness handed back is cleared here: the next test
            // on this thread must not start with it set.
            Thread.interrupted()
        }
    }

    /**
     * The directories whose owner marker cannot be written.
     *
     * The marker is written through a file channel, and a channel opened on an
     * interrupted thread reports the interrupt instead of doing the work: the
     * flag is still set when the failure arrives — catching it is not the same
     * as handling it.
     */
    private fun interruptedDirs(name: String): DiagnosticsDirs =
        DiagnosticsDirs(
            testClassSimpleName = name,
            root = Files.createTempDirectory("interrupted-post-body").toFile(),
            writeOwnerMarker = {
                Thread.currentThread().interrupt()
                throw ClosedByInterruptException()
            },
        )

    /** The directories whose owner marker cannot be written — for an ordinary reason. */
    private fun unwritableDirs(name: String): DiagnosticsDirs =
        DiagnosticsDirs(
            testClassSimpleName = name,
            root = Files.createTempDirectory("unwritable-post-body").toFile(),
            writeOwnerMarker = { throw IOException("the marker could not be written") },
        )

    /**
     * A collector whose *first* artifact is interrupted.
     *
     * The interrupt happens inside the diagnostics: the test itself failed with
     * an ordinary error, and the bundle is where the thread was interrupted.
     * The artifact after it has to be collected anyway — the collection clears
     * the flag instead of setting it.
     *
     * The [InterruptKind.CLOSED_BY_IO] artifact sets the flag itself before it
     * fails: that is what the I/O side of an interrupt looks like.
     */
    private fun interruptingCollector(
        kind: InterruptKind,
        secondArtifactRan: AtomicBoolean,
        flagDuringSecondArtifact: AtomicBoolean,
    ): FailureBundleCollector =
        FailureBundleCollector { dirs, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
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
                        Artifact(THE_INTERRUPTED_ARTIFACT) {
                            kind.fail()
                        },
                        Artifact("after.txt") {
                            flagDuringSecondArtifact.set(Thread.currentThread().isInterrupted)
                            secondArtifactRan.set(true)
                        },
                    ),
            )
        }

    /**
     * A collector whose *preparation* of the directory is interrupted.
     *
     * The preparation is a filesystem operation of its own, and it can be
     * interrupted like any other: the owner marker is written through a file
     * channel, and a channel opened on an interrupted thread reports the
     * interrupt instead of doing the work. The flag is still set when the
     * failure arrives — catching it is not the same as handling it.
     */
    private fun interruptedPreparationCollector(): FailureBundleCollector =
        FailureBundleCollector { _, testInstance, app, attempt, kermitBuffer, steps, highlightTag ->
            val dirs =
                DiagnosticsDirs(
                    testClassSimpleName = "InterruptedPreparation",
                    root = Files.createTempDirectory("interrupted-preparation").toFile(),
                    writeOwnerMarker = {
                        Thread.currentThread().interrupt()
                        throw ClosedByInterruptException()
                    },
                )
            FailureBundle.capture(
                dirs = dirs,
                testInstance = testInstance,
                app = app,
                attempt = attempt,
                kermitBuffer = kermitBuffer,
                steps = steps,
                highlightTag = highlightTag,
            )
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

    /**
     * The kinds of interrupt an artifact can report.
     */
    private enum class InterruptKind {
        /** The artifact was waiting and the interrupt woke it up. */
        THREAD {
            override fun fail(): Nothing = throw InterruptedException("the artifact was interrupted")
        },

        /** A blocking I/O operation was closed by the interrupt. */
        CLOSED_BY_IO {
            override fun fail(): Nothing {
                // The flag is set: the operation woke up because of it, and
                // nothing has cleared it since.
                Thread.currentThread().interrupt()
                throw ClosedByInterruptException()
            }
        },
        ;

        /** Fails the artifact the way this kind of interrupt fails. */
        abstract fun fail(): Nothing

        /** Whether [error] is the failure of this kind of interrupt. */
        fun matches(error: Throwable?): Boolean =
            when (this) {
                THREAD -> error is InterruptedException
                CLOSED_BY_IO -> error is ClosedByInterruptException
            }
    }

    private companion object {
        /**
         * The size of the test window.
         *
         * These tests mount the whole application and fail on purpose. The
         * usual 1024x768 would make every one of them slower than it needs to
         * be.
         */
        const val TEST_WINDOW_WIDTH = 320
        const val TEST_WINDOW_HEIGHT = 240

        /** The message of the failure the test body raises on purpose. */
        const val THE_ORIGINAL_FAILURE = "the original failure"

        /** The name of the artifact whose write is interrupted. */
        const val THE_INTERRUPTED_ARTIFACT = "interrupted.txt"
    }
}
