package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The removals of a publication that are refused.
 *
 * A removal is refused by returning false, not by throwing: the file is still
 * there. A refusal that is read as a success is what makes a rollback look
 * like it worked while the file the failed publication put there is still the
 * one at the destination — and a copy of the previous file that is still on the
 * disk is a leftover nobody was told about.
 */
class SyntheticBackupPublicationRemovalTest {
    @Test
    fun `a refused removal of a partial copy is surfaced beside the original failure`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem()
                        .writingPartially { it.contains(".backup") }
                        .refusingDelete { it.contains(".backup") },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the injected failure has to reach the caller")
            assertTrue(
                thrown.message?.contains("write") == true,
                "the original failure is what the caller reads: $thrown",
            )
            assertTrue(
                thrown.suppressed.any { it.message?.contains("could not remove publication path") == true },
                "a removal that was refused is not a removal that happened: ${thrown.suppressed.toList()}",
            )
            assertTrue(
                dir.listFiles().orEmpty().any { it.name.contains(".backup") },
                "the copy that could not be removed is still on the disk",
            )
        }

    @Test
    fun `a rollback that cannot remove the published archive is surfaced beside the original failure`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val archive = SyntheticBackupArchive.prepare(params())
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem()
                        .failing { it.startsWith("move:") && it.endsWith(sidecarPath) }
                        .refusingDelete { it == "delete:" + archivePath },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the injected failure has to reach the caller")
            assertTrue(
                thrown.message?.contains("move") == true,
                "the original failure is what the caller reads: $thrown",
            )
            assertTrue(
                thrown.suppressed.any { it.message?.contains("could not remove publication path") == true },
                "a rollback that could not remove the file says so: ${thrown.suppressed.toList()}",
            )
            assertTrue(
                File(archivePath).exists(),
                "the archive the rollback could not remove is still at the destination",
            )
        }

    @Test
    fun `a refused removal of a copy that is not needed is surfaced beside the original failure`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem()
                        .failing { it.startsWith("move:") && it.endsWith(archivePath) }
                        .refusingDelete { it.contains(".backup") },
                )

            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the injected failure has to reach the caller")
            assertTrue(
                thrown.message?.contains("move") == true,
                "the original failure is what the caller reads: $thrown",
            )
            assertTrue(
                thrown.suppressed.any { it.message?.contains("could not remove publication path") == true },
                "a copy that could not be removed says so: ${thrown.suppressed.toList()}",
            )
            assertTrue(
                dir.listFiles().orEmpty().any { it.name.contains(".backup") },
                "the copies that could not be removed are still on the disk",
            )
        }

    @Test
    fun `a refused removal of the copy of the previous file is reported and the publication stands`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher = SyntheticDatasetPublisher(TestFileSystem().refusingDelete { it.contains(".backup") })

            val outcome = publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)

            assertTrue(
                outcome.leftoverBackups.isNotEmpty(),
                "a copy that could not be removed has to be reported: ${outcome.leftoverBackups}",
            )
            assertTrue(
                outcome.leftoverBackups.all { File(it.path).exists() },
                "the copy that was left behind is the one that is reported: ${outcome.leftoverBackups}",
            )
            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifySidecarMatches(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                File(sidecarPath).readBytes(),
            )
        }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-removal-test").apply {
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
}
