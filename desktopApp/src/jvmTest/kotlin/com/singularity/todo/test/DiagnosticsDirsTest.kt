package com.singularity.todo.test

import com.singularity.todo.test.helpers.DiagnosticsDirs
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The directories of the attempts — the path contract of the failure bundle (#3431).
 *
 * The attempt directory used to be keyed by the test class and the attempt number
 * alone, so two methods of one class shared `attempt-1/`, and the bundle *deleted*
 * that directory before it wrote its own artifacts: the second method destroyed the
 * first method's diagnostics.
 *
 * These are the properties of the path that the bug was about — one owner, one
 * directory per attempt, nothing deleted. The harness-level proof that two methods
 * of one class keep two directories is in `FailureBundleAttemptDirectoryTest`.
 */
@Tag("fast")
class DiagnosticsDirsTest {
    @Test
    fun `two invocations of one class do not share an attempt directory`() {
        val first = DiagnosticsDirs("SomeTest")
        val second = DiagnosticsDirs("SomeTest")

        assertNotEquals(
            first.attemptDir(1).absolutePath,
            second.attemptDir(1).absolutePath,
            "two invocations of one class shared an attempt directory",
        )
    }

    @Test
    fun `the retries of one invocation share the invocation but not the attempt`() {
        val dirs = DiagnosticsDirs("SomeTest")

        assertEquals(
            dirs.attemptDir(1).parentFile.absolutePath,
            dirs.attemptDir(2).parentFile.absolutePath,
            "the retries of one invocation landed in different invocations",
        )
        assertNotEquals(
            dirs.attemptDir(1).absolutePath,
            dirs.attemptDir(2).absolutePath,
            "two attempts of one invocation shared a directory",
        )
    }

    @Test
    fun `the attempt directory sits under the class and the invocation`() {
        val dirs = DiagnosticsDirs("SomeTest", invocationId = "the-invocation")
        val attempt = dirs.attemptDir(1)

        assertEquals("SomeTest", attempt.parentFile.parentFile.name)
        assertEquals("the-invocation", attempt.parentFile.name)
        assertEquals("attempt-1", attempt.name)
        assertEquals(
            File("build/diagnostics").absolutePath,
            dirs.classDir.parentFile.absolutePath,
            "the diagnostics tree moved",
        )
    }

    @Test
    fun `the baseline stays class-scoped`() {
        val first = DiagnosticsDirs("SomeTest")
        val second = DiagnosticsDirs("SomeTest")

        assertEquals(
            first.baselineDir.absolutePath,
            second.baselineDir.absolutePath,
            "the baseline is class-scoped, not invocation-scoped",
        )
        assertTrue(
            first.baselineDir.absolutePath.startsWith(first.classDir.absolutePath),
            "the baseline left the class directory",
        )
    }

    @Test
    fun `the attempt directory is created exclusively`() {
        val root = temporaryRoot()
        val dirs = DiagnosticsDirs("SomeTest", root = root)

        val dir = dirs.prepareAttemptDir(1)

        assertTrue(dir.isDirectory, "the attempt directory was not created")
    }

    @Test
    fun `the same invocation may prepare its own directory again`() {
        val root = temporaryRoot()
        val dirs = DiagnosticsDirs("SomeTest", root = root)

        val first = dirs.prepareAttemptDir(1)
        val second = dirs.prepareAttemptDir(1)

        assertEquals(first.absolutePath, second.absolutePath, "the second preparation moved the directory")
        assertTrue(second.isDirectory, "the second preparation took the directory away")
    }

    @Test
    fun `a directory of another invocation is not adopted`() {
        val root = temporaryRoot()
        val dirs = DiagnosticsDirs("SomeTest", root = root)

        // A directory that is already there, with somebody else's artifacts in it.
        val foreign = dirs.attemptDir(1)
        foreign.mkdirs()
        val marker = File(foreign, "marker.txt")
        marker.writeText("somebody else's diagnostics")

        val failure = assertFailsWith<IOException> { dirs.prepareAttemptDir(1) }

        assertTrue(
            failure.message?.contains("another invocation") == true,
            "the refusal does not say what is wrong: " + failure.message,
        )
        assertTrue(marker.isFile, "the foreign artifacts were destroyed")
        assertEquals("somebody else's diagnostics", marker.readText(), "the foreign artifacts were overwritten")
    }

    @Test
    fun `an interrupt in the owner marker keeps its type`() {
        val root = temporaryRoot()
        val dirs =
            DiagnosticsDirs(
                testClassSimpleName = "SomeTest",
                root = root,
                writeOwnerMarker = { throw ClosedByInterruptException() },
            )

        // The interrupt is not wrapped in a plain IOException: the caller
        // classifies the failure of the preparation, and an interrupt that
        // lost its type on the way there would be lost with it.
        assertFailsWith<ClosedByInterruptException> { dirs.prepareAttemptDir(1) }
    }

    @Test
    fun `an interrupt in the owner marker read keeps its type`() {
        val root = temporaryRoot()
        val dirs =
            DiagnosticsDirs(
                testClassSimpleName = "SomeTest",
                root = root,
                readOwnerMarker = { throw ClosedByInterruptException() },
            )
        // The marker is read only when the directory is already there: the
        // first creation claims the directory instead of reading anything.
        dirs.attemptDir(1).mkdirs()

        // The interrupt is not swallowed into an answer of "no owner": a
        // plain null would turn it into "a directory of another invocation",
        // and the caller would see an ordinary filesystem error instead of an
        // interrupt — with the flag still set.
        assertFailsWith<ClosedByInterruptException> { dirs.prepareAttemptDir(1) }
    }

    @Test
    fun `a failure of the owner marker read is not swallowed`() {
        val root = temporaryRoot()
        val dirs =
            DiagnosticsDirs(
                testClassSimpleName = "SomeTest",
                root = root,
                readOwnerMarker = { throw IOException("the marker could not be read") },
            )
        dirs.attemptDir(1).mkdirs()

        val failure = assertFailsWith<IOException> { dirs.prepareAttemptDir(1) }

        assertEquals(
            "the marker could not be read",
            failure.message,
            "the failure of the read was swallowed into an answer about the owner",
        )
    }

    /** A root of its own, so that the test does not write into the real tree. */
    private fun temporaryRoot(): File = Files.createTempDirectory("diagnostics-dirs").toFile()
}
