package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The identity of the paths of one publication.
 *
 * A publication writes more than one path, and two paths that name one file
 * are one file written twice: the second half of the pair ends up under the
 * name of the first one. The paths are therefore told apart as the files they
 * are — however they are written — and a publication that would write one
 * file twice is refused before the destination is touched.
 *
 * Whether two names that differ only in case are one file is a question for
 * the filesystem, and the tests ask the filesystem they run on instead of
 * assuming one: the ones that need a case-insensitive filesystem are skipped
 * where there is none.
 */
class SyntheticBackupPublicationIdentityTest {
    @Test
    fun `the archive and the sidecar cannot name one file through a parent path`() =
        runTest {
            val dir = workDir()
            File(dir, "sub").mkdirs()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "sub/../dataset.zip").path
            val archive = SyntheticBackupArchive.prepare(params())

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "one file written twice has to be refused: " + failure)
            assertFalse(File(archivePath).exists(), "nothing may be published at a path claimed twice")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `the archive and the sidecar cannot name one file through a symlinked directory`() =
        runTest {
            val dir = workDir()
            val real = File(dir, "real").apply { mkdirs() }
            val link = File(dir, "link")
            symlinkOrSkip(link, real)
            val archivePath = File(real, "dataset.zip").path
            val sidecarPath = File(link, "dataset.zip").path
            val archive = SyntheticBackupArchive.prepare(params())

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "one file written twice has to be refused: " + failure)
            assertFalse(File(archivePath).exists(), "nothing may be published at a path claimed twice")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `two names that differ only in case are two files on a filesystem that tells the case apart`() {
        val dir = workDir()
        assumeTrue(!filesystemIgnoresCase(dir), "this filesystem does not tell the case apart")
        val lower = File(dir, "dataset.zip").path
        val upper = File(dir, "DATASET.ZIP").path
        File(lower).writeText("the lower one")

        assertFalse(
            PublicationPaths.isSameFile(lower, upper),
            "a name that differs only in case names another file here",
        )
    }

    @Test
    fun `two names that differ only in case are one file on a filesystem that ignores the case`() {
        val dir = workDir()
        assumeTrue(filesystemIgnoresCase(dir), "this filesystem tells the case apart")
        val lower = File(dir, "dataset.zip").path
        val upper = File(dir, "DATASET.ZIP").path
        File(lower).writeText("the file")

        assertTrue(
            PublicationPaths.isSameFile(lower, upper),
            "a name that differs only in case names the same file here",
        )
    }

    @Test
    fun `a path through a parent name and the path itself are one file`() {
        val dir = workDir()
        File(dir, "a").mkdirs()
        val direct = File(dir, "b.zip").path
        val throughParent = File(dir, "a/../b.zip").path

        assertTrue(
            PublicationPaths.isSameFile(direct, throughParent),
            "a parent name on the way to a file names the same file",
        )
    }

    @Test
    fun `two paths through different symlink names of one parent are one file`() {
        val dir = workDir()
        val real = File(dir, "real").apply { mkdirs() }
        val firstLink = File(dir, "first-link")
        val secondLink = File(dir, "second-link")
        symlinkOrSkip(firstLink, real)
        symlinkOrSkip(secondLink, real)

        assertTrue(
            PublicationPaths.isSameFile(File(firstLink, "b.zip").path, File(secondLink, "b.zip").path),
            "two symlink names of one parent name the same file",
        )
    }

    @Test
    fun `a symlinked parent above a directory that is not there yet names the same file`() {
        val dir = workDir()
        val real = File(dir, "real").apply { mkdirs() }
        val link = File(dir, "link")
        symlinkOrSkip(link, real)

        assertTrue(
            PublicationPaths.isSameFile(
                File(link, "new-dir/dataset.zip").path,
                File(real, "new-dir/dataset.zip").path,
            ),
            "a symlink above a directory that is not there yet names the same file",
        )
    }

    @Test
    fun `the archive and the sidecar cannot name one file through a symlink above a missing directory`() =
        runTest {
            val dir = workDir()
            val real = File(dir, "real").apply { mkdirs() }
            val link = File(dir, "link")
            symlinkOrSkip(link, real)
            val archivePath = File(link, "new-dir/dataset.zip").path
            val sidecarPath = File(real, "new-dir/dataset.zip").path
            val archive = SyntheticBackupArchive.prepare(params())

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                }.exceptionOrNull()

            assertTrue(failure is IllegalArgumentException, "one file written twice has to be refused: " + failure)
            assertFalse(
                File(real, "new-dir").exists(),
                "nothing may be written at a path claimed twice, not even the directory of it",
            )
            assertNoStagedFiles(dir)
        }

    @Test
    fun `the archive and the sidecar cannot name one existing file in another case`() =
        runTest {
            val dir = workDir()
            assumeTrue(filesystemIgnoresCase(dir), "this filesystem tells the case apart")
            val archivePath = File(dir, "dataset.zip").path
            val otherCasePath = File(dir, "DATASET.ZIP").path
            val archive = SyntheticBackupArchive.prepare(params())
            File(archivePath).writeText("the archive that is already there")

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(
                        archive,
                        archivePath,
                        sidecarBytes(archive),
                        otherCasePath,
                    )
                }.exceptionOrNull()

            assertTrue(
                failure is IllegalArgumentException,
                "one file written twice has to be refused: " + failure,
            )
            assertEquals(
                "the archive that is already there",
                File(archivePath).readText(),
                "the file that is claimed twice must not change",
            )
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a relative path and the absolute path of one file are one file`() {
        val dir = workDir()
        val file = File(dir, "dataset.zip")
        file.writeText("the file")

        assertTrue(
            PublicationPaths.isSameFile(file.path, file.absolutePath),
            "a relative name and the absolute name of one file name the same file",
        )
    }

    @Test
    fun `a relative path and the absolute path of one file that is not there yet are one file`() {
        val dir = workDir()
        val file = File(dir, "dataset.zip")

        assertTrue(
            PublicationPaths.isSameFile(file.path, file.absolutePath),
            "a relative name and the absolute name of one file name the same file",
        )
    }

    @Test
    fun `two publications of one destination spelled differently do not mix their content`() =
        runTest {
            val dir = workDir()
            File(dir, "sub").mkdirs()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val otherArchivePath = File(dir, "sub/../dataset.zip").path
            val otherSidecarPath = File(dir, "sub/../dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher = SyntheticDatasetPublisher()

            listOf(
                Triple(first, archivePath, sidecarPath),
                Triple(second, otherArchivePath, otherSidecarPath),
            ).map { (archive, output, sidecar) ->
                async(Dispatchers.Default) {
                    publisher.publishArchive(archive, output, sidecarBytes(archive), sidecar)
                }
            }.awaitAll()

            // One of the two publications wrote last, and the pair at the
            // destination is the pair of that one: a mix of the two would not
            // match the checksum of the sidecar.
            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifySidecarMatches(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                File(sidecarPath).readBytes(),
            )
            assertNoStagedFiles(dir)
        }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-identity-test").apply {
            deleteRecursively()
            mkdirs()
        }

    /**
     * A symlink, or the end of the test: a filesystem that does not have them
     * cannot show what a symlinked directory does to the identity of a path.
     */
    private fun symlinkOrSkip(
        link: File,
        target: File,
    ) {
        val failure =
            runCatching { Files.createSymbolicLink(link.toPath(), target.absoluteFile.toPath()) }.exceptionOrNull()
        assumeTrue(failure == null, "the filesystem has no symlinks: " + failure)
    }

    /** Whether the filesystem of the directory tells the case of the names apart. */
    private fun filesystemIgnoresCase(dir: File): Boolean {
        val probe = File(dir, "case-probe.bin")
        probe.writeBytes(byteArrayOf(1))
        val found = File(dir, "CASE-PROBE.BIN").exists()
        probe.delete()
        return found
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
