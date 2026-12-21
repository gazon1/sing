package com.singularity.todo.pkl

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

/**
 * The publication of a result, proved.
 *
 * The publication is the one moment where a build can destroy what it has
 * already produced: the result that is there is set aside, the new one is put
 * in its place, and everything in between can fail. The tests below are about
 * that in-between:
 *
 * - a publication that succeeds leaves the new result and nothing else;
 * - a publication that fails leaves the result of the build before it, byte
 *   for byte;
 * - a restoration that fails is reported TOGETHER with the publication that
 *   failed, and the copy that is left is named;
 * - a backup that cannot be removed is reported and does not undo the
 *   publication that succeeded.
 *
 * The failures are made on purpose: a filesystem that fails when a test asks
 * it to is the only way to prove that the mechanism does what it says.
 */
class PklFilesTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a first publication writes the result`() {
        val target = File(dir, "result")
        val staging = staging(target)
        File(staging, "a.txt").writeText("the result")

        PklFiles.publish(staging, target)

        assertEquals("the result", File(target, "a.txt").readText())
    }

    @Test
    fun `a publication replaces the result that was there`() {
        val target = File(dir, "result")
        File(target, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")

        PklFiles.publish(staging, target)

        assertEquals("the new result", File(target, "new.txt").readText())
        assertFalse(File(target, "old.txt").exists(), "the result of the build before it survived")
    }

    @Test
    fun `nothing is left behind after a successful publication`() {
        val target = File(dir, "result")
        File(target, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")

        PklFiles.publish(staging, target)

        assertFalse(staging.exists(), "the staging of a published result is still there")
        assertFalse(PklFiles.backupOf(target).exists(), "the backup of a published result is still there")
    }

    @Test
    fun `a failed publication leaves the result of the build before it alone`() {
        val target = File(dir, "result")
        File(target, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val before = File(target, "old.txt").readBytes()
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")
        val operations = ScriptedOperations(failMove = { source, _ -> source == staging })

        val failure = assertThrows<GradleException> { PklFiles.publish(staging, target, operations) }

        assertTrue(failure.message!!.contains("could not be published"), failure.message)
        assertTrue(
            before.contentEquals(File(target, "old.txt").readBytes()),
            "the result of the build before it changed",
        )
        assertFalse(File(target, "new.txt").exists(), "the result that could not be published is there anyway")
        assertFalse(PklFiles.backupOf(target).exists(), "the backup of a restored result is still there")
    }

    @Test
    fun `a failed restoration is reported together with the failed publication`() {
        val target = File(dir, "result")
        File(target, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")
        val operations =
            ScriptedOperations(
                failMove = { source, _ -> source == staging || source.name.contains(PklFiles.BACKUP_SUFFIX) },
            )

        val failure = assertThrows<GradleException> { PklFiles.publish(staging, target, operations) }

        assertTrue(failure.message!!.contains("could not be published"), failure.message)
        assertTrue(failure.message!!.contains("could not be restored"), failure.message)
        assertTrue(
            failure.message!!.contains(PklFiles.backupOf(target).path),
            "the failure does not name the copy that is left: ${failure.message}",
        )
    }

    @Test
    fun `a backup that cannot be removed is reported and does not undo the publication`() {
        val target = File(dir, "result")
        File(target, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")
        val operations = ScriptedOperations(failRemove = { removed -> removed.name.contains(PklFiles.BACKUP_SUFFIX) })

        val failure = assertThrows<GradleException> { PklFiles.publish(staging, target, operations) }

        assertTrue(failure.message!!.contains("could not be removed"), failure.message)
        assertEquals("the new result", File(target, "new.txt").readText(), "the publication was undone")
        assertTrue(PklFiles.backupOf(target).isDirectory, "the copy that is left is not there")
    }

    @Test
    fun `a leftover backup is put back when there is no result`() {
        val target = File(dir, "result")
        val backup = PklFiles.backupOf(target)
        File(backup, "old.txt").apply { parentFile.mkdirs() }.writeText("the old result")
        val staging = staging(target)
        File(staging, "new.txt").writeText("the new result")

        PklFiles.publish(staging, target)

        assertEquals("the new result", File(target, "new.txt").readText())
        assertFalse(backup.exists(), "the leftover of a failed publication is still there")
    }

    @Test
    fun `a file is published as well as a directory`() {
        val target = File(dir, "result.json")
        target.writeText("the old result")
        val staging = PklFiles.stagingOf(target)
        staging.writeText("the new result")

        PklFiles.publish(staging, target)

        assertEquals("the new result", target.readText())
        assertFalse(staging.exists(), "the staging of a published result is still there")
    }

    /** The staging of [target]: the place the result is prepared in. */
    private fun staging(target: File): File {
        val staging = PklFiles.stagingOf(target)
        staging.mkdirs()
        return staging
    }

    /**
     * The file operations of a publication, with the failures the test asks
     * for.
     *
     * The operations that are not asked to fail are the real ones: a test
     * that proved the mechanism against a fake filesystem would prove the
     * fake.
     */
    private class ScriptedOperations(
        private val failMove: (source: File, target: File) -> Boolean = { _, _ -> false },
        private val failRemove: (target: File) -> Boolean = { false },
    ) : PklFiles.Operations {
        override fun move(
            source: File,
            target: File,
        ) {
            if (failMove(source, target)) {
                throw IOException("the move of ${source.name} failed on purpose")
            }
            PklFiles.RealOperations.move(source, target)
        }

        override fun remove(target: File) {
            if (failRemove(target)) {
                throw IOException("the removal of ${target.name} failed on purpose")
            }
            PklFiles.RealOperations.remove(target)
        }
    }
}
