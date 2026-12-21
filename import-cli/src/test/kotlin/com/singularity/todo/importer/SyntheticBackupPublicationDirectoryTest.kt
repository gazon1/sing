package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The destination of a published dataset directory.
 *
 * A dataset directory is a fixture, not a backup: replacing one by accident
 * loses the dataset that was there, and no reader would notice that the two
 * were not the same one. The directory form therefore refuses a destination
 * that is there — whatever it is — and the tests hold it to that: an empty
 * directory, a directory with a dataset in it, a symlink that points nowhere,
 * and a destination that appears after the check.
 */
class SyntheticBackupPublicationDirectoryTest {
    @Test
    fun `a filesystem that cannot move the staged directory refuses the publication`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            val publisher =
                SyntheticDatasetPublisher(
                    moveDirectory = { _, destination ->
                        throw IOException("injected: the move failed: " + destination)
                    },
                )

            val failure =
                runCatchingCancellable {
                    publisher.publishDirectory(archive, target.path, sidecarBytes(archive))
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the publication has to fail")
            assertTrue(
                thrown.message?.contains("move failed") == true,
                "the failure has to say that the move failed: $thrown",
            )
            assertFalse(target.exists(), "no directory may be published when the move failed")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `an empty destination directory is not replaced`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            target.mkdirs()

            val failure = publish(archive, target)

            assertRefused(failure)
            assertTrue(target.isDirectory, "the directory that was there has to survive")
            assertTrue(target.listFiles()?.isEmpty() == true, "the directory that was there has to keep its content")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a destination directory with a dataset in it is not replaced`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            SyntheticDatasetPublisher().publishDirectory(archive, target.path, sidecarBytes(archive))
            val payload = File(target, BackupFormat.ENTRY_JSON_PAYLOAD)
            val published = payload.readBytes()

            val failure = publish(archive, target)

            assertRefused(failure)
            assertTrue(payload.readBytes().contentEquals(published), "the dataset that was there has to survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a destination that is a file is not replaced`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            target.writeText("the file that is there")

            val failure = publish(archive, target)

            assertRefused(failure)
            assertEquals("the file that is there", target.readText(), "the file that was there has to survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a destination symlink that points nowhere is not replaced`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            val linkFailure =
                runCatchingCancellable {
                    Files.createSymbolicLink(target.toPath(), File(dir, "nowhere").toPath())
                }.exceptionOrNull()
            assumeTrue(linkFailure == null, "the filesystem has no symlinks: " + linkFailure)

            val failure = publish(archive, target)

            assertRefused(failure)
            assertTrue(Files.isSymbolicLink(target.toPath()), "the symlink at the destination has to survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a destination that appears between the check and the move survives`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            val publisher =
                SyntheticDatasetPublisher(
                    moveDirectory = { staged, destination ->
                        Files.createDirectory(destination)
                        Files.move(staged, destination)
                    },
                )

            val failure =
                runCatchingCancellable {
                    publisher.publishDirectory(archive, target.path, sidecarBytes(archive))
                }.exceptionOrNull()

            assertRefused(failure)
            assertTrue(target.isDirectory, "the directory that appeared has to survive")
            assertTrue(target.listFiles()?.isEmpty() == true, "the directory that appeared has to keep its content")
            assertNoStagedFiles(dir)
        }

    /** Publishes the dataset to the destination and reads what the run answered. */
    private suspend fun publish(
        archive: SyntheticArchive,
        target: File,
    ): Throwable? =
        runCatchingCancellable {
            SyntheticDatasetPublisher().publishDirectory(archive, target.path, sidecarBytes(archive))
        }.exceptionOrNull()

    /** The refusal of a destination that is there. */
    private fun assertRefused(failure: Throwable?) {
        assertTrue(
            failure is IllegalArgumentException,
            "a destination that is there has to be refused: " + failure,
        )
        assertTrue(
            failure.message?.contains("already exists") == true,
            "the refusal has to say that the destination is there: " + failure,
        )
    }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-directory-test").apply {
            deleteRecursively()
            mkdirs()
        }

    private fun params(seed: Long = 7L) =
        GenerateParams(
            seed = seed,
            profile = null,
            tasks = 20,
            projects = 3,
            taskHierarchyDepth = 2,
            subtaskShare = 0.2,
            tags = 4,
            dependencyDensity = 0.1,
            notes = 2,
            checklistItems = 5,
        )

    private fun sidecarBytes(archive: SyntheticArchive): ByteArray =
        StableJson
            .encodeToString(GenerateManifest.serializer(), SyntheticBackupArchive.buildSidecar(archive))
            .encodeToByteArray()

    /** The publication must not leave the files it staged behind. */
    private fun assertNoStagedFiles(dir: File) {
        val leftovers =
            dir
                .listFiles()
                .orEmpty()
                .map { it.name }
                .filter { it.endsWith(".tmp") || it.endsWith(".backup") }
        assertTrue(leftovers.isEmpty(), "the publication left staged files behind: " + leftovers)
    }
}
