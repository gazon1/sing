package com.singularity.todo.test

import com.singularity.todo.test.helpers.Artifact
import com.singularity.todo.test.helpers.ArtifactError
import com.singularity.todo.test.helpers.DiagnosticsDirs
import com.singularity.todo.test.helpers.FailureBundle
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The error handling of the artifact collection (#3432).
 *
 * The collection used to wrap every artifact write in an inner `runCatching`, which
 * caught `Throwable` — so an `Error` or a `CancellationException` raised while an
 * artifact was produced was swallowed before the guard around it ever saw it. The
 * same operation was fatal in one place and invisible in another.
 *
 * The rules the collection follows now:
 * - an ordinary failure is **reported** and the remaining artifacts still run;
 * - a `CancellationException` and an `Error` **propagate**;
 * - an interrupt is reported, the interrupt flag is **cleared** (the remaining
 *   diagnostics have to be able to run), and the result says that the interrupt
 *   happened — the caller puts the flag back after the teardown. "An interrupt"
 *   is what `FailureClassification.isInterrupt` says it is: an
 *   `InterruptedException` and a `ClosedByInterruptException` — the same event
 *   seen from the I/O side, where catching it is not the same as handling it.
 */
@Tag("fast")
class FailureBundleCollectionTest {
    @Test
    fun `an ordinary failure is reported and the other artifacts still run`() {
        var secondRan = false

        val result =
            FailureBundle.collectArtifacts(
                listOf(
                    Artifact("first.txt") { throw IllegalStateException("the artifact failed") },
                    Artifact("second.txt") { secondRan = true },
                ),
            )

        assertEquals(1, result.errors.size, "the failure of one artifact was not reported: " + result.errors)
        assertEquals("first.txt", result.errors.single().name)
        assertTrue(result.errors.single().error is IllegalStateException)
        assertFalse(result.interrupted, "an ordinary failure was taken for an interrupt")
        assertTrue(secondRan, "a failing artifact cost the artifacts after it")
    }

    @Test
    fun `a cancellation reaches the caller`() {
        assertFailsWith<CancellationException> {
            FailureBundle.collectArtifacts(
                listOf(Artifact("cancelled.txt") { throw CancellationException("the run was cancelled") }),
            )
        }
    }

    @Test
    fun `an error reaches the caller`() {
        assertFailsWith<StackOverflowError> {
            FailureBundle.collectArtifacts(
                listOf(Artifact("errored.txt") { throw StackOverflowError("the artifact failed") }),
            )
        }
    }

    @Test
    fun `an interrupt is reported, the flag is cleared and the next artifact still runs`() {
        var secondRan = false
        var flagDuringSecondArtifact: Boolean? = null

        val result =
            FailureBundle.collectArtifacts(
                listOf(
                    Artifact("interrupted.txt") { throw InterruptedException("the thread was interrupted") },
                    Artifact("second.txt") {
                        flagDuringSecondArtifact = Thread.currentThread().isInterrupted
                        secondRan = true
                    },
                ),
            )

        assertEquals(1, result.errors.size, "the interrupt was not reported: " + result.errors)
        assertTrue(result.errors.single().error is InterruptedException)
        assertTrue(result.interrupted, "the interrupt was not reported to the caller")
        assertTrue(secondRan, "the interrupted artifact cost the artifacts after it")
        assertEquals(
            false,
            flagDuringSecondArtifact,
            "the remaining diagnostics ran with the interrupt flag set — every blocking call inside them fails",
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the collection set the interrupt flag: the flag belongs to the caller, which restores it after the teardown",
        )
    }

    @Test
    fun `a closed-by-interrupt failure is reported, the flag is cleared and the next artifact still runs`() {
        var secondRan = false
        var flagDuringSecondArtifact: Boolean? = null

        val result =
            FailureBundle.collectArtifacts(
                listOf(
                    Artifact("closed.txt") {
                        // The thread was interrupted: the blocking operation woke
                        // up and reported it, and the flag is still set — catching
                        // the failure is not the same as handling the interrupt.
                        Thread.currentThread().interrupt()
                        throw ClosedByInterruptException()
                    },
                    Artifact("second.txt") {
                        flagDuringSecondArtifact = Thread.currentThread().isInterrupted
                        secondRan = true
                    },
                ),
            )

        assertEquals(1, result.errors.size, "the failure was not reported: " + result.errors)
        assertTrue(result.errors.single().error is ClosedByInterruptException)
        assertTrue(result.interrupted, "the interrupt was not reported to the caller")
        assertTrue(secondRan, "the interrupted artifact cost the artifacts after it")
        assertEquals(
            false,
            flagDuringSecondArtifact,
            "the remaining diagnostics ran with the interrupt flag set — every blocking call inside them fails",
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the collection left the interrupt flag set: the flag belongs to the caller, which restores it " +
                "after the teardown",
        )
    }

    @Test
    fun `an interrupt in the preparation of the directory clears the flag and is reported as an interrupt`() {
        val dirs = interruptedPreparationDirs()
        val errors = mutableListOf<ArtifactError>()

        val preparation = FailureBundle.prepareAttemptDir(dirs, 1, errors)

        assertFalse(preparation.prepared, "a failed preparation prepared the directory")
        assertTrue(preparation.interrupted, "the interrupt of the preparation was not reported to the caller")
        assertEquals(1, errors.size, "the failed preparation was not reported: " + errors)
        assertTrue(
            errors.single().error is ClosedByInterruptException,
            "the reported failure is not the interrupt: " + errors.single().error,
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the preparation left the interrupt flag set: the flag belongs to the caller, which restores it after " +
                "the teardown",
        )
    }

    @Test
    fun `an ordinary failure of the preparation is not an interrupt`() {
        val dirs =
            DiagnosticsDirs(
                testClassSimpleName = "SomeTest",
                root = Files.createTempDirectory("failure-bundle-preparation").toFile(),
                writeOwnerMarker = { throw IOException("the marker could not be written") },
            )
        val errors = mutableListOf<ArtifactError>()

        val preparation = FailureBundle.prepareAttemptDir(dirs, 1, errors)

        assertFalse(preparation.prepared, "a failed preparation prepared the directory")
        assertFalse(preparation.interrupted, "an ordinary filesystem failure was taken for an interrupt")
        assertEquals(1, errors.size, "the failed preparation was not reported: " + errors)
        assertTrue(errors.single().error is IOException)
    }

    @Test
    fun `an interrupt in the owner marker read is classified as an interrupt`() {
        val dirs = interruptedOwnerReadDirs()
        val errors = mutableListOf<ArtifactError>()

        val preparation = FailureBundle.prepareAttemptDir(dirs, 1, errors)

        assertFalse(preparation.prepared, "a failed preparation prepared the directory")
        assertTrue(preparation.interrupted, "the interrupt of the preparation was not reported to the caller")
        assertEquals(1, errors.size, "the failed preparation was not reported: " + errors)
        assertTrue(
            errors.single().error is ClosedByInterruptException,
            "the reported failure is not the interrupt: " + errors.single().error,
        )
        assertFalse(
            Thread.currentThread().isInterrupted,
            "the preparation left the interrupt flag set: the flag belongs to the caller, which restores it after " +
                "the teardown",
        )
    }

    /**
     * The directories whose preparation is interrupted.
     *
     * The owner marker is written through a file channel, and a channel opened
     * on an interrupted thread reports the interrupt instead of doing the
     * work: the flag is still set when the failure arrives, and catching it is
     * not the same as handling it.
     */
    private fun interruptedPreparationDirs(): DiagnosticsDirs =
        DiagnosticsDirs(
            testClassSimpleName = "SomeTest",
            root = Files.createTempDirectory("failure-bundle-preparation").toFile(),
            writeOwnerMarker = {
                Thread.currentThread().interrupt()
                throw ClosedByInterruptException()
            },
        )

    /**
     * The directories whose owner marker cannot be read.
     *
     * The marker is read when the directory is already there, and it is read
     * through a file channel: a channel on an interrupted thread reports the
     * interrupt instead of the answer — and the flag is still set when the
     * failure arrives.
     */
    private fun interruptedOwnerReadDirs(): DiagnosticsDirs {
        val dirs =
            DiagnosticsDirs(
                testClassSimpleName = "SomeTest",
                root = Files.createTempDirectory("failure-bundle-owner-read").toFile(),
                readOwnerMarker = {
                    Thread.currentThread().interrupt()
                    throw ClosedByInterruptException()
                },
            )
        // The marker is read only when the directory is already there.
        dirs.attemptDir(1).mkdirs()
        return dirs
    }
}
