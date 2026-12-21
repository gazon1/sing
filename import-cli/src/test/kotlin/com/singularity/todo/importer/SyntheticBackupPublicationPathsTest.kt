package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The paths of a publication: the sidecar of an output, and the paths that
 * two publications share.
 *
 * A publication writes more than one path, and two publications that write to
 * one path are two publications of the same place. The sidecar of an output is
 * named after the whole output so that two different outputs never end up
 * writing one sidecar, and the publication lock of this CLI is one lock for
 * every publication, so two publications take their turn whatever they write.
 */
class SyntheticBackupPublicationPathsTest {
    @Test
    fun `two different outputs get two different sidecars`() {
        val zip = GeneratePublication(File("build/tmp/dataset.zip").path, asDirectory = false)
        val plain = GeneratePublication(File("build/tmp/dataset").path, asDirectory = false)

        assertEquals(
            File("build/tmp/dataset.zip.manifest.json").path,
            zip.sidecarPath,
            "the sidecar is named after the whole output",
        )
        assertEquals(
            File("build/tmp/dataset.manifest.json").path,
            plain.sidecarPath,
            "the sidecar is named after the whole output",
        )
        assertNotEquals(
            zip.sidecarPath,
            plain.sidecarPath,
            "two outputs may not share one sidecar",
        )
    }

    @Test
    fun `two outputs published at once keep their own sidecar`() =
        runTest {
            val dir = workDir()
            val zipOutput = File(dir, "dataset.zip").path
            val plainOutput = File(dir, "dataset").path
            val zip = GeneratePublication(zipOutput, asDirectory = false)
            val plain = GeneratePublication(plainOutput, asDirectory = false)
            val archives =
                listOf(params(seed = 1), params(seed = 2)).map { SyntheticBackupArchive.prepare(it) }
            val publisher = SyntheticDatasetPublisher()

            listOf(
                Triple(archives[0], zipOutput, zip.sidecarPath),
                Triple(archives[1], plainOutput, plain.sidecarPath),
            ).map { (archive, output, sidecar) ->
                async(Dispatchers.Default) {
                    publisher.publishArchive(archive, output, sidecarBytes(archive), sidecar)
                }
            }.awaitAll()

            assertPairMatches(zipOutput, zip.sidecarPath)
            assertPairMatches(plainOutput, plain.sidecarPath)
        }

    @Test
    fun `the archive and the sidecar cannot be published at the same path`() =
        runTest {
            val dir = workDir()
            val path = File(dir, "dataset.zip").path
            val archive = SyntheticBackupArchive.prepare(params())

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    SyntheticDatasetPublisher().publishArchive(archive, path, sidecarBytes(archive), path)
                }

            assertTrue(
                failure.message?.contains(path) == true,
                "the refusal says which path is claimed twice: $failure",
            )
            assertFalse(File(path).exists(), "nothing may be published at a path claimed twice")
        }

    @Test
    fun `two publications that share a path take their turn`() =
        runTest {
            val dir = workDir()
            val archivePath = File(dir, "dataset.zip").path
            val sharedPath = File(dir, "shared.manifest.json").path
            val otherArchivePath = File(dir, "other.zip").path
            val otherSidecarPath = File(dir, "other.manifest.json").path
            val events = mutableListOf<String>()
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val staged = CompletableDeferred<Unit>()
            val first = RecordingFileSystem(events = events).pausingAt(reached, release) { it.startsWith("move:") }
            val second = RecordingFileSystem(events = events).signallingWrites(staged)
            val publisher = SyntheticDatasetPublisher(first)
            val otherPublisher = SyntheticDatasetPublisher(second)
            val archive = SyntheticBackupArchive.prepare(params(seed = 1))
            val other = SyntheticBackupArchive.prepare(params(seed = 2))

            val firstPublication =
                async(Dispatchers.Default) {
                    publisher.publishArchive(archive, archivePath, sidecarBytes(archive), sharedPath)
                }
            // The first publication is inside its lock, between its moves.
            reached.await()

            val secondPublication =
                async(Dispatchers.Default) {
                    otherPublisher.publishArchive(other, otherArchivePath, sidecarBytes(other), sharedPath)
                }
            // The second publication wants the path the first one holds. It
            // stages its bytes and then waits for the lock: it cannot move
            // before the first one is done.
            staged.await()
            withContext(Dispatchers.Default) { delay(300) }

            assertTrue(
                events.none { it.startsWith("other") },
                "the second publication waits for the path they share: $events",
            )

            release.complete(Unit)
            firstPublication.await()
            secondPublication.await()

            assertTrue(
                events.any { it.startsWith("other") },
                "the second publication runs after the first one is done: $events",
            )
        }

    @Test
    fun `two publications of different destinations take their turn`() =
        runTest {
            val dir = workDir()
            val firstPath = File(dir, "first.zip").path
            val firstSidecar = File(dir, "first.manifest.json").path
            val secondPath = File(dir, "second.zip").path
            val secondSidecar = File(dir, "second.manifest.json").path
            val events = mutableListOf<String>()
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val staged = CompletableDeferred<Unit>()
            val firstArchive = SyntheticBackupArchive.prepare(params(seed = 1))
            val secondArchive = SyntheticBackupArchive.prepare(params(seed = 2))

            val holder =
                async(Dispatchers.Default) {
                    withTimeout(30.seconds) {
                        SyntheticDatasetPublisher(
                            RecordingFileSystem(events = events).pausingAt(reached, release) { it.startsWith("move:") },
                        ).publishArchive(
                            firstArchive,
                            firstPath,
                            sidecarBytes(firstArchive),
                            firstSidecar,
                        )
                    }
                }
            // The first publication is inside its lock, between its moves.
            reached.await()

            val waiter =
                async(Dispatchers.Default) {
                    withTimeout(30.seconds) {
                        SyntheticDatasetPublisher(
                            RecordingFileSystem(events = events).signallingWrites(staged),
                        ).publishArchive(
                            secondArchive,
                            secondPath,
                            sidecarBytes(secondArchive),
                            secondSidecar,
                        )
                    }
                }
            // The second publication stages its bytes and then waits for the
            // lock: the lock of this CLI is one lock, so it waits even though
            // the two publications write to different places.
            staged.await()
            withContext(Dispatchers.Default) { delay(300) }

            assertTrue(
                events.none { it.startsWith("second") },
                "the second publication waits for the lock of the first one: $events",
            )

            release.complete(Unit)
            holder.await()
            waiter.await()

            assertTrue(
                events.any { it.startsWith("second") },
                "the second publication runs after the first one is done: $events",
            )
            assertPairMatches(firstPath, firstSidecar)
            assertPairMatches(secondPath, secondSidecar)
        }

    @Test
    fun `two publications that share two paths do not deadlock`() =
        runTest {
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val holder =
                async(Dispatchers.Default) {
                    withTimeout(30.seconds) {
                        PublicationLock.withPublicationLock {
                            holding.complete(Unit)
                            release.await()
                        }
                    }
                }
            holding.await()

            // The one lock of this CLI has no order to disagree about: two
            // publications whose sets of paths overlap wait for each other
            // instead of waiting for each other forever.
            val waiter =
                async(Dispatchers.Default) {
                    withTimeout(30.seconds) {
                        PublicationLock.withPublicationLock { }
                    }
                }

            release.complete(Unit)
            holder.await()
            waiter.await()
        }

    /** The archive at one path and the sidecar at another describe one dataset. */
    private suspend fun assertPairMatches(
        archivePath: String,
        sidecarPath: String,
    ) {
        val read = JvmBackupCodec().import(archivePath, JvmFileSystem()).getOrThrow()
        SyntheticBackupArchive.verifySidecarMatches(
            read.manifestBytes,
            read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
            File(sidecarPath).readBytes(),
        )
    }

    /** A directory of this test's own, so a run leaves nothing behind. */
    private fun workDir(): File =
        File("build/tmp/publication-paths-test").apply {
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

/**
 * A filesystem that records the moves it performs.
 *
 * The record is what the test reads: the order of the moves of two
 * publications is what says whether they interleaved.
 */
private class RecordingFileSystem(
    private val delegate: FileSystem = JvmFileSystem(),
    private val events: MutableList<String> = mutableListOf(),
) : FileSystem by delegate {
    /** The signal that the paused operation has been reached. */
    var reached: CompletableDeferred<Unit>? = null

    /** The gate the paused operation waits at. */
    var release: CompletableDeferred<Unit>? = null

    /** The operations that wait at the gate. */
    private var waits: (String) -> Boolean = { false }

    /** The signal that a write has happened. */
    private var writeSignal: CompletableDeferred<Unit>? = null

    /** Waits at the operations the predicate names. */
    fun pausingAt(
        reached: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        predicate: (String) -> Boolean,
    ): RecordingFileSystem {
        this.reached = reached
        this.release = release
        waits = predicate
        return this
    }

    /** Signals the given deferred when a write happens. */
    fun signallingWrites(signal: CompletableDeferred<Unit>): RecordingFileSystem {
        writeSignal = signal
        return this
    }

    override suspend fun writeBytes(
        path: String,
        data: ByteArray,
    ) {
        writeSignal?.complete(Unit)
        delegate.writeBytes(path, data)
    }

    override suspend fun move(
        from: String,
        to: String,
    ) {
        synchronized(events) { events += File(to).name }
        if (waits("move:" + from + "->" + to)) {
            reached?.complete(Unit)
            release?.await()
        }
        delegate.move(from, to)
    }
}
