package com.singularity.todo.test.helpers

import kotlinx.coroutines.CancellationException
import java.nio.channels.ClosedByInterruptException

/**
 * One classification of a test failure, applied by every retry layer.
 *
 * The Desktop suite had two retry layers and neither of them excluded a
 * failure kind, so an interrupt, a cancellation and a fatal error were retried
 * like an ordinary assertion failure. Retrying an interrupt leaves the *next*
 * attempt running with the interrupt flag set, and retrying a fatal error
 * re-runs the very operation that caused it.
 *
 * | Throwable                          | Retried? | Failure bundle collected? |
 * |-----------------------------------|----------|---------------------------|
 * | ordinary AssertionError/Exception | yes      | yes                       |
 * | InterruptedException              | no       | yes                       |
 * | ClosedByInterruptException        | no       | yes                       |
 * | CancellationException             | no       | no                        |
 * | fatal Error (VirtualMachineError, | no       | no                        |
 * | ThreadDeath)                      |          |                           |
 *
 * The bundle is skipped for a cancellation and for a fatal error on purpose:
 * both of them mean the run is over, and the capture would only add work to a
 * JVM that is already in trouble.
 */
object FailureClassification {
    /** A cancellation — the run was called off, not broken. */
    fun isCancellation(throwable: Throwable): Boolean = throwable is CancellationException

    /**
     * An interrupt — the thread was asked to stop.
     *
     * [ClosedByInterruptException] is the same event seen from the I/O side:
     * a blocking read woke up because the thread was interrupted.
     */
    fun isInterrupt(throwable: Throwable): Boolean =
        throwable is InterruptedException || throwable is ClosedByInterruptException

    /** A fatal error — the JVM itself is in trouble. */
    @Suppress("DEPRECATION") // ThreadDeath is deprecated, but it is still a fatal error.
    fun isFatal(throwable: Throwable): Boolean = throwable is VirtualMachineError || throwable is ThreadDeath

    /** Whether the failure may be retried. */
    fun isRetryable(throwable: Throwable): Boolean =
        !isCancellation(throwable) && !isInterrupt(throwable) && !isFatal(throwable)

    /** Whether the failure bundle is worth collecting. */
    fun collectsBundle(throwable: Throwable): Boolean = !isCancellation(throwable) && !isFatal(throwable)
}

/**
 * Runs a best-effort diagnostic operation.
 *
 * The diagnostics of a test are best-effort: an ordinary failure of one of
 * them must not fail a passing test — a missing `a11y.txt` is a gap in the
 * report, not a failure of the run. But three kinds of failure are not
 * ordinary, and the same table that classifies them decides here:
 *
 * - a **cancellation** — the run was called off, and it must not look like
 *   a success;
 * - an **interrupt** — the thread was told to stop, and the flag may well
 *   still be set;
 * - an **`Error`** — the JVM itself is in trouble. An `Error` is not an
 *   `Exception`, so it never reaches the `catch` below: it propagates on its
 *   own.
 *
 * An interrupt has to reach the caller: a diagnostics step that swallowed it
 * would report a test as passed while the thread was interrupted, and the
 * flag would reach the teardown of the framework — which breaks when it is
 * set.
 *
 * @param block the operation; an ordinary failure of it is swallowed.
 * @return the value of the operation, or null when it failed ordinarily.
 */
inline fun <T> runBestEffortDiagnostic(block: () -> T): T? =
    try {
        block()
    } catch (e: Exception) {
        // A cancellation and an interrupt are not ordinary failures: they
        // reach the caller, which is the one that knows what to do with them.
        if (FailureClassification.isCancellation(e) || FailureClassification.isInterrupt(e)) {
            throw e
        }
        null
    }

/**
 * Runs a best-effort diagnostic operation, with a fallback for an ordinary failure.
 *
 * The same policy as [runBestEffortDiagnostic], with a fallback that says what
 * went wrong: an ordinary failure of the operation is a gap in the report, and
 * the fallback is what the report carries instead of the value. A cancellation
 * and an interrupt still reach the caller, and an `Error` still propagates.
 *
 * @param fallback the value that replaces the result of an ordinary failure.
 * @param block the operation.
 */
inline fun <T> runBestEffortDiagnostic(
    fallback: (Throwable) -> T,
    block: () -> T,
): T =
    try {
        block()
    } catch (e: Exception) {
        // A cancellation and an interrupt are not ordinary failures: they
        // reach the caller, which is the one that knows what to do with them.
        if (FailureClassification.isCancellation(e) || FailureClassification.isInterrupt(e)) {
            throw e
        }
        fallback(e)
    }
