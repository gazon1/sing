@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.attachments

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.test.fakes.MapFileSystem
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("fast")
class AttachmentStorageTest {
    @Test
    fun saveFileWritesDataToCorrectPath() =
        runTest {
            val fs = MapFileSystem()
            val storage = AttachmentStorage(fs, "/attachments")

            val taskId = "task1"
            val attId = "att_test123"
            val ext = "png"
            val sourceData = "test image data".toByteArray()

            // Write source file
            fs.writeBytes("/tmp/test.png", sourceData)

            val result = storage.saveFile(taskId, attId, "/tmp/test.png", ext)

            assertTrue(result.isSuccess)
            val path = result.getOrThrow()
            assertTrue(path.contains(taskId))
            assertTrue(path.contains(attId))
            assertTrue(path.endsWith(".png"))
        }

    @Test
    fun computeChecksumReturnsStableHash() =
        runTest {
            val fs = MapFileSystem()
            val storage = AttachmentStorage(fs, "/attachments")

            fs.writeBytes("/test/file.txt", "hello world".toByteArray())

            val checksum1 = storage.computeChecksum("/test/file.txt").getOrThrow()
            val checksum2 = storage.computeChecksum("/test/file.txt").getOrThrow()

            assertEquals(checksum1, checksum2)
            assertEquals(64, checksum1.length) // SHA-256 hex length
        }

    @Test
    fun computeChecksumFailsForMissingFile() =
        runTest {
            val fs = MapFileSystem()
            val storage = AttachmentStorage(fs, "/attachments")

            val result = storage.computeChecksum("/nonexistent/file.txt")
            assertTrue(result.isFailure)
        }

    @Test
    fun deleteFileRemovesFile() =
        runTest {
            val fs = MapFileSystem()
            val storage = AttachmentStorage(fs, "/attachments")

            fs.writeBytes("/test/delete.txt", "data".toByteArray())
            assertEquals(true, fs.exists("/test/delete.txt"))

            val result = storage.deleteFile("/test/delete.txt")
            assertTrue(result.isSuccess)
            assertEquals(false, fs.exists("/test/delete.txt"))
        }

    @Test
    fun fileExistsReturnsCorrectStatus() =
        runTest {
            val fs = MapFileSystem()
            val storage = AttachmentStorage(fs, "/attachments")

            fs.writeBytes("/test/exists.txt", "data".toByteArray())

            assertEquals(true, storage.fileExists("/test/exists.txt"))
            assertEquals(false, storage.fileExists("/test/missing.txt"))
        }

    /**
     * A copy that fails halfway leaves the file that was there.
     *
     * The bytes of a copy land in a file of their own first, and only a copy
     * that finished is moved over the destination. A destination that was
     * there before the copy is therefore still there, whole, when the copy
     * dies in the middle - a half written file never takes the place of a
     * file the account had.
     */
    @Test
    fun aCopyThatFailsHalfwayLeavesTheFileThatWasThere() =
        runTest {
            val fs = MapFileSystem()
            val log = Logger(loggerConfigInit(CommonWriter()), "attachment-storage")
            fs.writeBytes("/source.bin", "the bytes of the source".encodeToByteArray())
            fs.writeBytes("/attachments/there.bin", "the bytes that were there".encodeToByteArray())
            val failing = FailingWriteFileSystem(fs) { path -> path.contains(".part-") }
            val storage = AttachmentStorage(failing, "/attachments")

            val copied = storage.copyFile("/source.bin", "/attachments/there.bin", log)

            assertTrue(copied.isFailure, "the copy must fail: the disk gave up halfway")
            assertEquals(
                "the bytes that were there".encodeToByteArray().toList(),
                fs.readBytes("/attachments/there.bin").toList(),
                "the file that was there is still there: the copy did not touch it",
            )
            assertEquals(
                listOf("/source.bin", "/attachments/there.bin"),
                fs.storedFiles().keys.toList(),
                "the half file of the failed copy is taken away",
            )
        }

    /**
     * A file system whose writes fail on the paths the test names.
     *
     * The write fails after one byte: a copy that dies in the middle is the
     * case this is here for, and a write that fails before the first byte
     * would leave nothing behind to clean up.
     */
    private class FailingWriteFileSystem(private val delegate: FileSystem, private val failsOn: (String) -> Boolean) :
        FileSystem by delegate {
        override fun openWrite(path: String): ByteSink {
            val sink = delegate.openWrite(path)
            if (!failsOn(path)) return sink
            return object : ByteSink {
                private var failed = false

                override fun write(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    if (failed) throw IOException("the disk gave up on " + path)
                    failed = true
                    sink.write(buffer, offset, minOf(1, length))
                    throw IOException("the disk gave up on " + path)
                }

                override fun close() = sink.close()
            }
        }
    }
}
