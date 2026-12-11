package com.singularity.todo.importer

import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The failures of a publication that did not reach its end.
 *
 * A publication that fails has to leave the destination as it was: the
 * previous pair where there was one, and nothing where there was none. The
 * rollback knows the difference — a file that was there before is put back, a
 * file that was not is removed — and the tests hold it to both.
 */
class SyntheticBackupPublicationFailureTest {
    @Test
    fun `a failed publication without a previous archive removes what it published`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val archive = SyntheticBackupArchive.prepare(params())
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().failing { it.startsWith("move:") && it.endsWith(sidecarPath) },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertFalse(
                File(archivePath).exists(),
                "the archive that was published has to be removed when there was no previous one",
            )
            assertFalse(File(sidecarPath).exists(), "the sidecar was never published")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a cancellation while the previous file is copied aside keeps the previous pair`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)
            val publishedArchive = File(archivePath).readBytes()
            val publishedSidecar = File(sidecarPath).readBytes()

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem()
                        .failing { it.startsWith("write:") && it.contains(".backup") }
                        .withFailure { CancellationException("injected: the publication was cancelled") },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            assertTrue(failure.isFailure, "the cancellation has to reach the caller")
            assertContentEquals(publishedArchive, File(archivePath).readBytes(), "the previous archive must survive")
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a cancellation and a failing rollback keep both failures visible`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)
            val publishedSidecar = File(sidecarPath).readBytes()

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem()
                        .failing {
                            it.startsWith("move:") &&
                                (it.endsWith(sidecarPath) || it.contains(".backup"))
                        }.withFailure { operation ->
                            if (operation.contains(".backup")) {
                                IOException("injected: the rollback failed")
                            } else {
                                CancellationException("injected: the publication was cancelled")
                            }
                        },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the cancellation has to reach the caller")
            assertTrue(thrown is CancellationException, "the cancellation is what the caller reads: $thrown")
            assertTrue(
                thrown.suppressed.any { it.message?.contains("the rollback failed") == true },
                "the failure of the rollback is surfaced beside the cancellation: ${thrown.suppressed.toList()}",
            )
            assertContentEquals(
                publishedSidecar,
                File(sidecarPath).readBytes(),
                "the sidecar of the previous dataset was never replaced",
            )
        }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-failure-test").apply {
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
