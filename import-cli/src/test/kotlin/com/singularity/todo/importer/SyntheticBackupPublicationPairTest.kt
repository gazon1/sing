package com.singularity.todo.importer

import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The contract of the publication of an archive and its sidecar.
 *
 * The archive and the sidecar are one unit: a reader that finds a sidecar
 * whose checksum is not the one of the archive it holds refuses the pair. So
 * a publication that leaves a sidecar describing another archive is as broken
 * as a publication that leaves a half-written archive — and the publisher
 * refuses the half a pair before it touches the destination.
 */
class SyntheticBackupPublicationPairTest {
    @Test
    fun `a sidecar path without sidecar bytes is refused before the destination is touched`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)
            val publishedArchive = File(archivePath).readBytes()
            val publishedSidecar = File(sidecarPath).readBytes()

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher = SyntheticDatasetPublisher()

            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes = null, sidecarPath = sidecarPath)
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "the half a pair has to be refused: " + failure)
            assertContentEquals(
                publishedArchive,
                File(archivePath).readBytes(),
                "the archive at its path must not change",
            )
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the sidecar must not change")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `sidecar bytes without a sidecar path are refused as well`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val archive = SyntheticBackupArchive.prepare(params())

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(
                        archive,
                        archivePath,
                        sidecarBytes(archive),
                        sidecarPath = null,
                    )
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "the half a pair has to be refused: " + failure)
            assertFalse(File(archivePath).exists(), "nothing may be published")
            assertNoStagedFiles(dir)
        }

    private fun workDir(): File =
        File("build/tmp/publication-pair-test").apply {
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
            .toByteArray()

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
