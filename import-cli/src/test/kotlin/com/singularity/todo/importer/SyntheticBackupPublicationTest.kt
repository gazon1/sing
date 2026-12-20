package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The publication of a generated dataset.
 *
 * The promise the final path makes is that whatever is there is a complete,
 * verified dataset. These tests hold that promise against the failures that
 * used to break it: a write that fails half way, a sidecar that cannot be
 * written, a move that does not happen, a cancellation in the middle of it,
 * two runs that publish at once.
 */
class SyntheticBackupPublicationTest {
    @Test
    fun `a failed archive write leaves no artifact behind`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val publisher = SyntheticDatasetPublisher(TestFileSystem().failing { it.startsWith("write:") })

            val failure = runCatching { publisher.publishArchive(archive, File(dir, "dataset.zip").path) }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertFalse(File(dir, "dataset.zip").exists(), "no half-written archive may be left behind")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a failed sidecar write leaves no archive behind`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val publisher = SyntheticDatasetPublisher(TestFileSystem().failing { it.contains("manifest.json") })

            val failure =
                runCatching {
                    publisher.publishArchive(archive, File(dir, "dataset.zip").path, sidecarBytes(archive), sidecarPath)
                }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertFalse(File(dir, "dataset.zip").exists(), "an archive without its sidecar may not be published")
            assertFalse(File(sidecarPath).exists())
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a sidecar of another dataset is never published`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params(seed = 1))
            val other = SyntheticBackupArchive.prepare(params(seed = 2))
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path

            val failure =
                runCatching {
                    SyntheticDatasetPublisher()
                        .publishArchive(archive, archivePath, sidecarBytes(other), sidecarPath)
                }

            assertTrue(failure.isFailure, "a sidecar that describes another dataset has to be refused")
            assertFalse(File(archivePath).exists(), "nothing may be published next to a wrong sidecar")
            assertFalse(File(sidecarPath).exists())
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a failed sidecar publication keeps the previous archive and sidecar`() =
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
                    TestFileSystem().failing { it.contains(".tmp->") && it.endsWith("manifest.json") },
                )
            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertContentEquals(publishedArchive, File(archivePath).readBytes(), "the previous archive must survive")
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a failed first move keeps the previous archive and sidecar`() =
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
                    TestFileSystem().failing { it.contains(".tmp->") && it.endsWith("dataset.zip") },
                )
            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertContentEquals(publishedArchive, File(archivePath).readBytes(), "the previous archive must survive")
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a cancellation after the archive is published restores the previous pair`() =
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
                        .failing { it.contains(".tmp->") && it.endsWith("manifest.json") }
                        .withFailure { CancellationException("injected: the publication was cancelled") },
                )
            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            assertTrue(failure.isFailure, "the cancellation has to reach the caller")
            assertContentEquals(
                publishedArchive,
                File(archivePath).readBytes(),
                "the cancellation must not leave the new archive published without its sidecar",
            )
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a cancellation before the archive is published keeps the previous pair`() =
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
                        .failing { it.contains(".tmp->") && it.endsWith("dataset.zip") }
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
    fun `a cancellation after the move that happened restores the previous pair`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)
            val publishedArchive = File(archivePath).readBytes()
            val publishedSidecar = File(sidecarPath).readBytes()

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().waitingAfter { it.contains(".tmp->") && it.endsWith("dataset.zip") }.also {
                        it.entered = entered
                        it.release = release
                    },
                )
            val publication =
                launch(Dispatchers.Default) {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }
            entered.await()
            assertFalse(
                File(archivePath).readBytes().contentEquals(publishedArchive),
                "the new archive has to be at its path when the publication is cancelled",
            )

            publication.cancel()
            publication.join()

            assertContentEquals(
                publishedArchive,
                File(archivePath).readBytes(),
                "a move that happened has to be undone, even when the call never returned",
            )
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a rollback that fails keeps the original failure`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().failing {
                        (it.contains(".tmp->") && it.endsWith("manifest.json")) || it.contains(".backup->")
                    },
                )
            val failure =
                runCatching {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the injected failure has to reach the caller")
            assertTrue(
                thrown.message?.contains("manifest.json") == true,
                "the original failure is what the caller reads: $thrown",
            )
            assertTrue(
                thrown.suppressed.any { it.message?.contains(".backup") == true },
                "the rollback failure is surfaced beside the original one: ${thrown.suppressed.toList()}",
            )
        }

    @Test
    fun `a published archive passes verification and its sidecar matches it`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path

            SyntheticDatasetPublisher().publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)

            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifyDatasetBytes(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
            )
            SyntheticBackupArchive.verifySidecarMatches(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                File(sidecarPath).readBytes(),
            )
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a dataset that does not validate is never published`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val broken =
                SyntheticArchive(
                    dataset = archive.dataset,
                    manifest = archive.manifest,
                    payloadBytes = archive.payloadBytes,
                    manifestBytes = "not a manifest".encodeToByteArray(),
                )

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishArchive(broken, File(dir, "dataset.zip").path)
                }

            assertTrue(failure.isFailure, "a dataset that does not validate has to be refused")
            assertFalse(File(dir, "dataset.zip").exists())
            assertNoStagedFiles(dir)
        }

    @Test
    fun `the previous archive stays at its path while the replacement is published`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)
            val publishedArchive = File(archivePath).readBytes()

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().waiting { it.contains(".tmp->") && it.endsWith("dataset.zip") }.also {
                        it.entered = entered
                        it.release = release
                    },
                )
            val publication =
                launch(Dispatchers.Default) {
                    publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)
                }
            entered.await()

            assertTrue(File(archivePath).exists(), "the previous archive must be there while the new one is published")
            assertContentEquals(
                publishedArchive,
                File(archivePath).readBytes(),
                "the previous archive must be readable while the new one is published",
            )

            release.complete(Unit)
            publication.join()
        }

    @Test
    fun `the directory form publishes its sidecar inside the directory`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")

            SyntheticDatasetPublisher().publishDirectory(archive, target.path, sidecarBytes(archive))

            assertTrue(File(target, BackupFormat.ENTRY_MANIFEST).isFile)
            assertTrue(File(target, BackupFormat.ENTRY_JSON_PAYLOAD).isFile)
            assertTrue(File(target, SIDECAR_NAME).isFile, "the sidecar travels with the directory")
            SyntheticBackupArchive.verifySidecarMatches(
                File(target, BackupFormat.ENTRY_MANIFEST).readBytes(),
                File(target, BackupFormat.ENTRY_JSON_PAYLOAD).readBytes(),
                File(target, SIDECAR_NAME).readBytes(),
            )
            assertNoStagedFiles(dir)
        }

    @Test
    fun `the directory form refuses a destination that is already there`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            SyntheticDatasetPublisher().publishDirectory(archive, target.path)

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishDirectory(archive, target.path)
                }

            assertTrue(failure.isFailure, "a dataset directory is not overwritten by accident")
            assertTrue(File(target, BackupFormat.ENTRY_JSON_PAYLOAD).isFile, "the first dataset must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a corrupted directory sidecar is not published`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params(seed = 1))
            val other = SyntheticBackupArchive.prepare(params(seed = 2))
            val target = File(dir, "dataset")

            val failure =
                runCatching {
                    SyntheticDatasetPublisher().publishDirectory(archive, target.path, sidecarBytes(other))
                }

            assertTrue(failure.isFailure, "a sidecar that describes another dataset has to be refused")
            assertFalse(target.exists(), "nothing may be published with a wrong sidecar")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a failed directory write leaves no dataset directory behind`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val target = File(dir, "dataset")
            val publisher = SyntheticDatasetPublisher(TestFileSystem().failing { it.contains("payload.json") })

            val failure =
                runCatching {
                    publisher.publishDirectory(archive, target.path, sidecarBytes(archive))
                }

            assertTrue(failure.isFailure, "the injected failure has to reach the caller")
            assertFalse(target.exists(), "no half-written dataset directory may be left behind")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `two publications of one destination cannot publish a mixed pair`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val publisher = SyntheticDatasetPublisher(TestFileSystem().slowing(50))
            val archives = listOf(params(seed = 1), params(seed = 2)).map { SyntheticBackupArchive.prepare(it) }

            archives
                .map { archive ->
                    async(Dispatchers.Default) {
                        publisher.publishArchive(archive, archivePath, sidecarBytes(archive), sidecarPath)
                    }
                }.awaitAll()

            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifySidecarMatches(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                File(sidecarPath).readBytes(),
            )
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a reader refuses a sidecar that describes another dataset`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val published = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(published, archivePath, sidecarBytes(published), sidecarPath)

            val other = SyntheticBackupArchive.prepare(params(seed = 2))
            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            val refusal =
                runCatching {
                    SyntheticBackupArchive.verifySidecarMatches(
                        read.manifestBytes,
                        read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                        sidecarBytes(other),
                    )
                }

            assertTrue(refusal.isFailure, "a sidecar of another dataset must be refused")
        }

    @Test
    fun `a move the filesystem cannot make leaves the previous dataset in place`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val published = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(published, archivePath, sidecarBytes(published), sidecarPath)
            val publishedArchive = File(archivePath).readBytes()
            val publishedSidecar = File(sidecarPath).readBytes()

            val replacement = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().failing { it.startsWith("move:") }.withFailure {
                        AtomicMoveNotSupportedException(it, it, "injected: the move is not atomic")
                    },
                )
            val failure =
                runCatching {
                    publisher.publishArchive(replacement, archivePath, sidecarBytes(replacement), sidecarPath)
                }

            assertTrue(failure.isFailure, "a move that cannot be made atomically has to fail")
            assertContentEquals(publishedArchive, File(archivePath).readBytes(), "the previous archive must survive")
            assertContentEquals(publishedSidecar, File(sidecarPath).readBytes(), "the previous sidecar must survive")
            assertNoStagedFiles(dir)
        }

    @Test
    fun `a cleanup failure does not replace the failure that caused it`() =
        runTest {
            val dir = workDir()
            val archive = SyntheticBackupArchive.prepare(params())
            val archivePath = File(dir, "dataset.zip").path
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().failing { it.startsWith("write:") || it.startsWith("delete:") },
                )

            val failure = runCatching { publisher.publishArchive(archive, archivePath) }

            val thrown = assertNotNull(failure.exceptionOrNull(), "the injected failure has to reach the caller")
            assertTrue(
                thrown.message?.contains("write") == true,
                "the original failure is what the caller reads: $thrown",
            )
            assertTrue(
                thrown.suppressed.any { it.message?.contains("delete") == true },
                "the cleanup failure is surfaced beside the original one: ${thrown.suppressed.toList()}",
            )
            assertFalse(File(archivePath).exists(), "no archive may be published by a failed run")
        }

    @Test
    fun `a backup that cannot be removed is reported and the publication stands`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sidecarPath = File(dir, "dataset.manifest.json").path
            val first = SyntheticBackupArchive.prepare(params(seed = 1))
            SyntheticDatasetPublisher().publishArchive(first, archivePath, sidecarBytes(first), sidecarPath)

            val second = SyntheticBackupArchive.prepare(params(seed = 2))
            val publisher =
                SyntheticDatasetPublisher(
                    TestFileSystem().failing {
                        it.startsWith("delete:") &&
                            it.contains(".backup")
                    },
                )

            val outcome = publisher.publishArchive(second, archivePath, sidecarBytes(second), sidecarPath)

            val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifySidecarMatches(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
                File(sidecarPath).readBytes(),
            )
            assertTrue(
                outcome.leftoverBackups.isNotEmpty(),
                "a copy that could not be removed has to be reported: ${outcome.leftoverBackups}",
            )
            assertTrue(
                outcome.leftoverBackups.all { File(it.path).exists() },
                "the copy that was left behind is the one that is reported: ${outcome.leftoverBackups}",
            )
        }

    @Test
    fun `a cancelled publication stops waiting for the lock`() =
        runTest {
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                launch(Dispatchers.Default) {
                    PublicationLock.withPublicationLock {
                        held.complete(Unit)
                        release.await()
                    }
                }
            held.await()

            val waiter =
                launch(Dispatchers.Default) {
                    PublicationLock.withPublicationLock { error("the cancelled publication must not enter the lock") }
                }
            waiter.cancelAndJoin()

            assertTrue(waiter.isCancelled, "the cancelled publication has to stop waiting")
            release.complete(Unit)
            holder.join()
        }

    @Test
    fun `the archive sidecar sits next to the archive and the directory sidecar inside it`() {
        assertEquals(
            File("build/tmp/dataset.zip.manifest.json").path,
            GeneratePublication(File("build/tmp/dataset.zip").path, asDirectory = false).sidecarPath,
        )
        assertEquals(
            File("build/tmp/dataset.bin.manifest.json").path,
            GeneratePublication(File("build/tmp/dataset.bin").path, asDirectory = false).sidecarPath,
        )
        assertEquals(
            File("build/tmp/dataset", SIDECAR_NAME).path,
            GeneratePublication(File("build/tmp/dataset").path, asDirectory = true).sidecarPath,
        )
    }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-test").apply {
            deleteRecursively()
            mkdirs()
        }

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

/**
 * A filesystem that fails, waits or slows down the operation the test names.
 *
 * The seam is the project's own filesystem port, so the failure lands where
 * the real one would: in the write, in the move, in the delete.
 */
internal class TestFileSystem(private val delegate: FileSystem = JvmFileSystem()) : FileSystem by delegate {
    /** The operations that fail. */
    private var fails: (String) -> Boolean = { false }

    /** The failure a failing operation throws. */
    private var failure: (String) -> Throwable = { IOException("injected failure: " + it) }

    /** The operations whose removal is refused without deleting the file. */
    private var refusesDelete: (String) -> Boolean = { false }

    /** The operations that write their bytes and then fail. */
    private var writesPartially: (String) -> Boolean = { false }

    /** The operations that wait for the gate. */
    private var waits: (String) -> Boolean = { false }

    /** The operations that wait for the gate after they have happened. */
    private var waitsAfter: (String) -> Boolean = { false }

    /** How long the operations take. */
    private var slowMillis: Long = 0

    /** The signal that the waiting operation has been reached. */
    var entered: CompletableDeferred<Unit>? = null

    /** The gate the waiting operation waits for. */
    var release: CompletableDeferred<Unit>? = null

    /** Fails the operations the predicate names. */
    fun failing(predicate: (String) -> Boolean): TestFileSystem {
        fails = predicate
        return this
    }

    /** Fails the operations the predicate names, with the failure this one throws. */
    fun withFailure(failure: (String) -> Throwable): TestFileSystem {
        this.failure = failure
        return this
    }

    /**
     * Refuses the removal of the paths the predicate names.
     *
     * The refusal is a `false`, not an exception: that is how the real
     * filesystem says that a file it could not remove is still there.
     */
    fun refusingDelete(predicate: (String) -> Boolean): TestFileSystem {
        refusesDelete = predicate
        return this
    }

    /**
     * Writes the bytes of the paths the predicate names, and fails after them.
     *
     * The file is on the disk and the write failed: the half-written copy a
     * publication has to clean up after itself.
     */
    fun writingPartially(predicate: (String) -> Boolean): TestFileSystem {
        writesPartially = predicate
        return this
    }

    /** Waits at the operations the predicate names. */
    fun waiting(predicate: (String) -> Boolean): TestFileSystem {
        waits = predicate
        return this
    }

    /**
     * Waits at the operations the predicate names, once they have happened.
     *
     * The seam is for the operations that mutate the filesystem and then
     * suspend: a move that renamed the file and only afterwards lost its
     * caller to a cancellation is the case the rollback has to survive.
     */
    fun waitingAfter(predicate: (String) -> Boolean): TestFileSystem {
        waitsAfter = predicate
        return this
    }

    /** Takes the given time. */
    fun slowing(millis: Long): TestFileSystem {
        slowMillis = millis
        return this
    }

    override suspend fun writeBytes(
        path: String,
        data: ByteArray,
    ) {
        await("write:" + path)
        if (fails("write:" + path)) throw failure("write:" + path)
        delegate.writeBytes(path, data)
        if (writesPartially("write:" + path)) throw failure("write:" + path)
    }

    override fun openWrite(path: String): ByteSink =
        if (fails("write:" + path)) FailingSink() else delegate.openWrite(path)

    override suspend fun move(
        from: String,
        to: String,
    ) {
        await("move:" + from + "->" + to)
        if (fails("move:" + from + "->" + to)) throw failure("move:" + from + "->" + to)
        delegate.move(from, to)
        awaitAfter("move:" + from + "->" + to)
    }

    override suspend fun delete(path: String): Boolean {
        if (fails("delete:" + path)) throw failure("delete:" + path)
        if (refusesDelete("delete:" + path)) return false
        return delegate.delete(path)
    }

    /** Waits at the operation the test names, and takes the time the test asks for. */
    private suspend fun await(operation: String) {
        if (slowMillis > 0) delay(slowMillis)
        if (!waits(operation)) return
        entered?.complete(Unit)
        release?.await()
    }

    /** Waits at the operation the test names, after the operation has happened. */
    private suspend fun awaitAfter(operation: String) {
        if (!waitsAfter(operation)) return
        entered?.complete(Unit)
        release?.await()
    }
}

/** A sink that fails on the first byte written into it. */
private class FailingSink : ByteSink {
    override fun write(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Unit = throw IOException("injected write failure")

    override fun close() = Unit
}
