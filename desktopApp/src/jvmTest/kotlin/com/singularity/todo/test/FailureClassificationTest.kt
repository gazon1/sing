package com.singularity.todo.test

import com.singularity.todo.test.helpers.FailureClassification
import com.singularity.todo.test.helpers.runBestEffortDiagnostic
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one classification table of the retry policy (#3433).
 *
 * The Desktop suite had two retry layers and neither of them excluded a failure
 * kind: an interrupt, a cancellation and a fatal error were all retried like an
 * ordinary assertion failure. The table below is the contract both layers have
 * to follow, and this class states it in one place — the harness applies it,
 * and the tests of the harness prove the application.
 *
 * | Throwable                          | Retried? | Bundle collected? |
 * |-----------------------------------|----------|-------------------|
 * | ordinary AssertionError/Exception | yes      | yes               |
 * | InterruptedException              | no       | yes               |
 * | ClosedByInterruptException        | no       | yes               |
 * | CancellationException             | no       | no                |
 * | fatal Error                       | no       | no                |
 */
@Tag("fast")
class FailureClassificationTest {
    @Test
    fun `an ordinary failure is retried and collected`() {
        assertTrue(FailureClassification.isRetryable(AssertionError("boom")))
        assertTrue(FailureClassification.collectsBundle(AssertionError("boom")))

        assertTrue(FailureClassification.isRetryable(IllegalStateException("boom")))
        assertTrue(FailureClassification.collectsBundle(IllegalStateException("boom")))
    }

    @Test
    fun `an interrupt is not retried but keeps its bundle`() {
        assertFalse(FailureClassification.isRetryable(InterruptedException("boom")))
        assertTrue(FailureClassification.collectsBundle(InterruptedException("boom")))

        assertFalse(FailureClassification.isRetryable(ClosedByInterruptException()))
        assertTrue(FailureClassification.collectsBundle(ClosedByInterruptException()))
    }

    @Test
    fun `a cancellation is neither retried nor collected`() {
        val cancellation = CancellationException("boom")

        assertFalse(FailureClassification.isRetryable(cancellation))
        assertFalse(FailureClassification.collectsBundle(cancellation))
    }

    @Test
    fun `a fatal error is neither retried nor collected`() {
        // A StackOverflowError is constructed, never raised: the test needs the
        // *kind* of throwable, not a real stack overflow.
        val fatal = StackOverflowError("boom")

        assertFalse(FailureClassification.isRetryable(fatal))
        assertFalse(FailureClassification.collectsBundle(fatal))
    }

    @Test
    fun `a best-effort diagnostic swallows an ordinary failure`() {
        val result = runBestEffortDiagnostic<String> { throw IOException("the write failed") }

        assertEquals(null, result, "an ordinary failure of a diagnostic was not swallowed")
    }

    @Test
    fun `a best-effort diagnostic lets a cancellation through`() {
        // A cancelled run must not look like a success.
        assertFailsWith<CancellationException> {
            runBestEffortDiagnostic<String> { throw CancellationException("the run was cancelled") }
        }
    }

    @Test
    fun `a best-effort diagnostic lets an error through`() {
        // An Error stays an Error.
        assertFailsWith<StackOverflowError> {
            runBestEffortDiagnostic<String> { throw StackOverflowError("the diagnostic failed") }
        }
    }

    @Test
    fun `a best-effort diagnostic lets an interrupt through`() {
        // An interrupt must reach the harness: a diagnostics step that
        // swallowed it would report the test as passed while the thread was
        // interrupted.
        assertFailsWith<InterruptedException> {
            runBestEffortDiagnostic<String> { throw InterruptedException("the thread was interrupted") }
        }
    }

    @Test
    fun `a best-effort diagnostic lets a closed channel interrupt through`() {
        // The same policy for the interrupt of a blocking channel.
        assertFailsWith<ClosedByInterruptException> {
            runBestEffortDiagnostic<String> { throw ClosedByInterruptException() }
        }
    }

    @Test
    fun `a best-effort diagnostic with a fallback uses the fallback for an ordinary failure`() {
        val result =
            runBestEffortDiagnostic(
                fallback = { error: Throwable -> "<unavailable: ${error.message}>" },
            ) {
                throw IOException("the read failed")
            }

        assertEquals(
            "<unavailable: the read failed>",
            result,
            "the fallback of an ordinary failure is not what the report carries",
        )
    }

    @Test
    fun `a best-effort diagnostic with a fallback does not use it for an interrupt`() {
        // The fallback is for an ordinary failure. An interrupt that arrives
        // instead of the value must reach the caller — a fallback string would
        // turn it into "the artifact is unavailable" and lose it.
        assertFailsWith<InterruptedException> {
            runBestEffortDiagnostic(fallback = { _: Throwable -> "<unavailable>" }) {
                throw InterruptedException("the thread was interrupted")
            }
        }
        assertFailsWith<ClosedByInterruptException> {
            runBestEffortDiagnostic(fallback = { _: Throwable -> "<unavailable>" }) {
                throw ClosedByInterruptException()
            }
        }
    }

    @Test
    fun `a best-effort diagnostic with a fallback does not use it for a cancellation or an error`() {
        // A cancelled run must not look like a success, and an Error stays an
        // Error — neither of them is "the artifact is unavailable".
        assertFailsWith<CancellationException> {
            runBestEffortDiagnostic(fallback = { _: Throwable -> "<unavailable>" }) {
                throw CancellationException("the run was cancelled")
            }
        }
        assertFailsWith<StackOverflowError> {
            runBestEffortDiagnostic(fallback = { _: Throwable -> "<unavailable>" }) {
                throw StackOverflowError("the diagnostic failed")
            }
        }
    }
}
