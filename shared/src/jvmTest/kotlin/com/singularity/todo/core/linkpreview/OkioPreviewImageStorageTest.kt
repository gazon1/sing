@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.linkpreview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.ForwardingSink
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [OkioPreviewImageStorage] against a **real** filesystem.
 *
 * The claims this storage makes — that a create-new write really refuses a taken id,
 * that a file written is a file on disk with the bytes that were given, that a deleted
 * file is gone — are claims about a filesystem, and a fake filesystem cannot make
 * them. So these tests run against the real one, in a directory that is thrown away
 * afterwards.
 *
 * The directory comes from JUnit: every test is handed a temporary directory of its
 * own, and JUnit removes the whole tree when the test ends — whether it passed or
 * failed. The directory is unique per test, because JUnit runs the methods of a
 * class concurrently and two tests sharing a directory would race on the same files.
 */
@Tag("slow")
@Tag("slow:data")
class OkioPreviewImageStorageTest {
    private val fileSystem = FileSystem.SYSTEM

    /**
     * A directory of its own inside the temporary directory JUnit handed the test.
     *
     * JUnit removes the tree it created when the test ends, so nothing is left
     * behind on the disk of the machine that ran the test.
     */
    private fun tempDirectory(root: File): Path =
        Files.createTempDirectory(root.toPath(), "preview-image-test").toString().toPath()

    /** The storage on a directory the test can look at. */
    private fun storageIn(directory: Path): OkioPreviewImageStorage =
        OkioPreviewImageStorage(fileSystem = fileSystem, directory = directory)

    /** The storage on a directory of its own inside the test's temporary directory. */
    private fun storage(root: File): OkioPreviewImageStorage = storageIn(tempDirectory(root))

    /** The same storage, on a filesystem that fails where it is told to. */
    private fun storage(
        root: File,
        fs: FileSystem,
    ): OkioPreviewImageStorage = OkioPreviewImageStorage(fileSystem = fs, directory = tempDirectory(root))

    @Test
    fun `a written image is on disk with the bytes that were given`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)
        val bytes = byteArrayOf(1, 2, 3, 4, 5)

        assertTrue(sut.write("img-1", bytes))

        val path = sut.pathOf("img-1").toPath()
        assertTrue(sut.exists("img-1"))
        assertContentEquals(bytes, fileSystem.read(path) { readByteArray() })
    }

    @Test
    fun `a write under an id that is taken is refused and changes nothing`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)
        assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))

        val accepted = sut.write("img-1", byteArrayOf(9, 9, 9))

        assertFalse(accepted, "a published id must not be overwritten")
        assertContentEquals(
            byteArrayOf(1, 2, 3),
            fileSystem.read(sut.pathOf("img-1").toPath()) { readByteArray() },
            "the refused write changed the file",
        )
    }

    @Test
    fun `a deleted image is gone and the delete says it was there`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)
        sut.write("img-1", byteArrayOf(1, 2, 3))

        assertTrue(sut.delete("img-1"))
        assertFalse(sut.exists("img-1"))
    }

    @Test
    fun `deleting an image that is not there says so instead of pretending`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)

        assertFalse(sut.delete("img-never-written"))
    }

    @Test
    fun `the listing reports every image with its size`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)
        sut.write("img-1", ByteArray(10))
        sut.write("img-2", ByteArray(20))

        val listed = sut.list().associate { it.id to it.sizeBytes }

        assertEquals(setOf("img-1", "img-2"), listed.keys)
        assertEquals(10L, listed.getValue("img-1"))
        assertEquals(20L, listed.getValue("img-2"))
    }

    @Test
    fun `a file that is not an image is not listed as one`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)
        sut.write("img-1", ByteArray(10))
        fileSystem.write(sut.pathOf("img-1").toPath().parent!! / "stray.txt") { writeUtf8("not an image") }

        val listed = sut.list().map { it.id }

        assertEquals(listOf("img-1"), listed)
    }

    @Test
    fun `a write that cannot be closed is a failed write and leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failClose = true))

        val failure = assertFailsWith<IOException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the sink could not be closed", failure.message)
        assertFalse(sut.exists("img-1"), "a failed write must leave no file behind")
    }

    @Test
    fun `a cleanup that fails does not hide why the write failed`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failClose = true, failDelete = true))

        val failure = assertFailsWith<IOException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the sink could not be closed", failure.message)
        assertEquals(
            listOf("the file could not be deleted"),
            failure.suppressed.map { it.message },
            "the cleanup failure belongs to the write failure, not over it",
        )
        assertTrue(sut.exists("img-1"), "the file stays for the reconciler to find")
    }

    @Test
    fun `a write under an id that is taken touches nothing and deletes nothing`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failDelete = true))
        assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))

        val accepted = sut.write("img-1", byteArrayOf(9, 9, 9))

        assertFalse(accepted, "a published id must not be overwritten")
        assertTrue(sut.exists("img-1"), "the file that was there is not ours to delete")
        assertContentEquals(
            byteArrayOf(1, 2, 3),
            fileSystem.read(sut.pathOf("img-1").toPath()) { readByteArray() },
            "the refused write changed the file",
        )
    }

    @Test
    fun `a write that is cancelled is a failed write and leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val sut =
            storage(dir, FaultInjectingFileSystem(failCloseWith = CancellationException("the write was cancelled")))

        val failure = assertFailsWith<CancellationException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the write was cancelled", failure.message)
        assertFalse(sut.exists("img-1"), "a cancelled write must leave no file behind")
    }

    @Test
    fun `a write that fails with a runtime failure leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failWriteWith = RuntimeException("the write failed")))

        val failure = assertFailsWith<RuntimeException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the write failed", failure.message)
        assertFalse(sut.exists("img-1"), "a failed write must leave no file behind")
    }

    @Test
    fun `a flush that fails with a runtime failure leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failFlushWith = RuntimeException("the flush failed")))

        val failure = assertFailsWith<RuntimeException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the flush failed", failure.message)
        assertFalse(sut.exists("img-1"), "a failed write must leave no file behind")
    }

    @Test
    fun `a close that fails with a runtime failure leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir, FaultInjectingFileSystem(failCloseWith = RuntimeException("the close failed")))

        val failure = assertFailsWith<RuntimeException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the close failed", failure.message)
        assertFalse(sut.exists("img-1"), "a failed write must leave no file behind")
    }

    @Test
    fun `a cleanup that fails does not hide a runtime failure`(
        @TempDir dir: File,
    ) = runTest {
        val sut =
            storage(
                dir,
                FaultInjectingFileSystem(
                    failWriteWith = RuntimeException("the write failed"),
                    failDelete = true,
                ),
            )

        val failure = assertFailsWith<RuntimeException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the write failed", failure.message)
        assertEquals(
            listOf("the file could not be deleted"),
            failure.suppressed.map { it.message },
            "the cleanup failure belongs to the write failure, not over it",
        )
        assertTrue(sut.exists("img-1"), "the file stays for the reconciler to find")
    }

    @Test
    fun `a cleanup that fails does not hide the cancellation`(
        @TempDir dir: File,
    ) = runTest {
        val sut =
            storage(
                dir,
                FaultInjectingFileSystem(
                    failCloseWith = CancellationException("the write was cancelled"),
                    failDelete = true,
                ),
            )

        val failure = assertFailsWith<CancellationException> { sut.write("img-1", byteArrayOf(1, 2, 3)) }

        assertEquals("the write was cancelled", failure.message, "the cancellation is the failure the caller hears")
        assertEquals(
            listOf("the file could not be deleted"),
            failure.suppressed.map { it.message },
            "the cleanup failure belongs to the write failure, not over it",
        )
        assertTrue(sut.exists("img-1"), "the file stays for the reconciler to find")
    }

    @Test
    fun `a write whose coroutine is cancelled mid-write leaves nothing behind`(
        @TempDir dir: File,
    ) = runTest {
        val job = Job()
        val scope = CoroutineScope(coroutineContext + job)
        val sut =
            storage(
                dir,
                FaultInjectingFileSystem(
                    onWrite = { job.cancel(CancellationException("the write was cancelled")) },
                ),
            )

        val failure =
            assertFailsWith<CancellationException> {
                scope
                    .async {
                        sut.write(
                            "img-1",
                            byteArrayOf(1, 2, 3),
                        )
                    }.await()
            }

        assertEquals("the write was cancelled", failure.message, "the cancellation is the failure the caller hears")
        assertFalse(sut.exists("img-1"), "a cancelled write must leave no file behind")
    }

    // ─── The boundary of the id ──────────────────────────────────────────

    @Test
    fun `an empty id names nothing and is refused`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)

        assertFalse(sut.write("", byteArrayOf(1, 2, 3)), "an empty id is not a file name")
        assertEquals(emptyList(), sut.list(), "nothing was written under an empty id")
    }

    @Test
    fun `an id that climbs out of the directory is refused`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")
        val outside = root / "escape.img"

        assertFalse(sut.write("../escape", byteArrayOf(1, 2, 3)), "the id climbs out of the directory")
        assertFalse(fileSystem.exists(outside), "the write went outside the storage directory")
        assertEquals(emptyList(), sut.list())
    }

    @Test
    fun `an id that climbs out with a windows separator is refused`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")

        assertFalse(sut.write("..\\escape", byteArrayOf(1, 2, 3)), "the id climbs out with a backslash")
        assertFalse(fileSystem.exists(root / "escape.img"), "the write went outside the storage directory")
        assertEquals(emptyList(), sut.list(), "nothing was written under a climbing id")
    }

    @Test
    fun `an absolute path is refused as an id`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")
        val outside = root / "absolute.img"

        assertFalse(sut.write(outside.toString(), byteArrayOf(1, 2, 3)), "a path is not an id")
        assertFalse(fileSystem.exists(outside), "the write went outside the storage directory")
    }

    @Test
    fun `an id that carries a directory separator is refused`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")

        assertFalse(sut.write("nested/img", byteArrayOf(1, 2, 3)), "a separator is not part of an id")
        assertFalse(fileSystem.exists(root / "images" / "nested"), "the write made a directory of its own")
        assertEquals(emptyList(), sut.list())
    }

    @Test
    fun `a delete cannot reach a file outside the storage directory`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")
        val outside = root / "secret.img"
        // The storage directory has to be there: a path that climbs out of a
        // directory that does not exist reaches nothing, and the test would
        // prove nothing.
        sut.write("img-1", byteArrayOf(1, 2, 3))
        fileSystem.write(outside) { writeUtf8("not ours to delete") }

        val deleted = sut.delete("../secret")

        assertFalse(deleted, "a climbing id deletes nothing")
        assertTrue(fileSystem.exists(outside), "the file outside the directory is still there")
        fileSystem.delete(outside)
    }

    @Test
    fun `an existence check cannot reach a file outside the storage directory`(
        @TempDir dir: File,
    ) = runTest {
        val root = tempDirectory(dir)
        val sut = storageIn(root / "images")
        val outside = root / "secret.img"
        // The storage directory has to be there: a path that climbs out of a
        // directory that does not exist reaches nothing, and the test would
        // prove nothing.
        sut.write("img-1", byteArrayOf(1, 2, 3))
        fileSystem.write(outside) { writeUtf8("not ours to look for") }

        assertFalse(sut.exists("../secret"), "a climbing id finds nothing")
        fileSystem.delete(outside)
    }

    @Test
    fun `a path is not handed out for an id that is not a file name`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)

        assertFailsWith<IllegalArgumentException> { sut.pathOf("../escape") }
        assertFailsWith<IllegalArgumentException> { sut.pathOf("") }
    }

    @Test
    fun `an ordinary id still works after the ids that are refused`(
        @TempDir dir: File,
    ) = runTest {
        val sut = storage(dir)

        assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))
        assertTrue(sut.exists("img-1"))
        assertTrue(sut.delete("img-1"))
    }
}

/**
 * A filesystem that fails exactly where it is told to.
 *
 * The close of a sink is the failure that matters and the one a disk gives rarely:
 * the file is created, the bytes are written and flushed, and only the close says
 * no. The delete is broken the same way, for the case where the cleanup of a failed
 * write fails as well. Everything else is the real filesystem, so the file that is
 * left behind is a real file.
 */
internal class FaultInjectingFileSystem(
    failClose: Boolean = false,
    failDelete: Boolean = false,
    private val failCloseWith: Throwable? = null,
    private val failWriteWith: Throwable? = null,
    private val failFlushWith: Throwable? = null,
    private val onWrite: (() -> Unit)? = null,
) : ForwardingFileSystem(FileSystem.SYSTEM) {
    /** Whether the close of a sink says no. Can be changed while the test runs. */
    var failClose: Boolean = failClose

    /** Whether a delete says no. Can be changed while the test runs. */
    var failDelete: Boolean = failDelete

    override fun sink(
        file: Path,
        mustCreate: Boolean,
    ): Sink {
        val sink = super.sink(file, mustCreate)
        val closeFailure = failCloseWith ?: if (failClose) IOException("the sink could not be closed") else null
        val writeFailure = failWriteWith
        val flushFailure = failFlushWith
        val onWrite = onWrite
        // The sink is only wrapped when something is going to fail: a sink that is
        // left alone is the real one, and the file it writes is a real file.
        val faults = listOfNotNull(closeFailure, writeFailure, flushFailure)
        if (faults.isEmpty() && onWrite == null) return sink
        return object : ForwardingSink(sink) {
            override fun write(
                source: Buffer,
                byteCount: Long,
            ) {
                // The write happens, and the world changes under it: the caller
                // is cancelled while the bytes are on their way to the disk.
                onWrite?.invoke()
                // A write that fails with something the disk never says — a
                // runtime failure — is still a failed write.
                writeFailure?.let { throw it }
                super.write(source, byteCount)
            }

            override fun flush() {
                super.flush()
                // The bytes are on the disk, but the flush says no.
                flushFailure?.let { throw it }
            }

            override fun close() {
                // The bytes are on disk and the file is closed; the close is what
                // says no, and the caller has to hear it.
                super.close()
                val failure = closeFailure ?: return
                throw failure
            }
        }
    }

    override fun delete(
        path: Path,
        mustExist: Boolean,
    ) {
        if (failDelete) throw IOException("the file could not be deleted")
        super.delete(path, mustExist)
    }
}
