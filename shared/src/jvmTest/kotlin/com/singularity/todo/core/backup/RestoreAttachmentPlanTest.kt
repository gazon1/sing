package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.test.fakes.MapFileSystem
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The copies a restore takes belong to that restore alone.
 *
 * ## What these tests are about
 *
 * A restore takes a copy of every attachment file the account already has,
 * before it writes over it, and puts the copy back when the restore does not
 * land. The copy lives on the disk, under the attachment directory, and
 * nothing else points at it.
 *
 * Two things can go wrong with such a copy, and both are about ownership:
 *
 * - Two restores of the same attachment used to share one copy path, so the
 *   first restore to finish took away the copy the second one was about to
 *   put back - and the account lost a file it still had.
 * - A copy that fails halfway left half a file behind: a fragment of the
 *   account that nothing points at and nothing will clean up. A planning that
 *   fails or is cancelled left the copies it had already taken behind as
 *   well.
 *
 * The tests below are in-memory: the file system is a fake, and the failures
 * are injected into the writing of the copy.
 */
@Tag("fast")
class RestoreAttachmentPlanTest {
    private val fs = MapFileSystem()
    private val storage = AttachmentStorage(fs, "/attachments")
    private val log = Logger(loggerConfigInit(CommonWriter()), "restore-plan")

    /**
     * Two restores of the same attachment keep their copies apart.
     *
     * The copy is taken before the restore writes, and the restore that does
     * not land puts the copy back. A copy that is shared by two restores is a
     * copy one of them takes away from the other: the account ends up with
     * the archive's file where it had its own.
     */
    @Test
    fun `two restores keep their copies apart`() =
        runTest {
            storage.saveBytes("task-1", "attachment-1", "the bytes the account had".encodeToByteArray(), "")

            val first = planRestoreFiles(storage, payload("attachment-1"), bytesOf("attachment-1"), log)
            val second = planRestoreFiles(storage, payload("attachment-1"), bytesOf("attachment-1"), log)

            val firstCopy = first.files.single().copyPath
            val secondCopy = second.files.single().copyPath
            assertNotEquals(firstCopy, secondCopy, "the two restores keep their copies apart")

            first.release(storage, log)

            assertTrue(
                storage.fileExists(secondCopy!!),
                "the copy of the second restore is still there: the first one did not take it away",
            )
        }

    /**
     * A copy that fails halfway leaves nothing behind.
     *
     * A copy is written in pieces, and a copy that dies in the middle is a
     * half file: not a file anybody can use, and a file nobody will ever
     * clean up. The copy that failed is taken away - the destination was not
     * there before the copy, so nothing is lost by taking it away.
     */
    @Test
    fun `a copy that fails halfway leaves nothing behind`() =
        runTest {
            storage.saveBytes("task-1", "attachment-1", "the bytes the account had".encodeToByteArray(), "")
            val failing = FailingCopyFileSystem(fs) { path -> path.contains(".restore") }

            assertFailsWith<IOException> {
                planRestoreFiles(failing.storage(), payload("attachment-1"), bytesOf("attachment-1"), log)
            }

            assertTrue(
                failing.listDir("/attachments/.restore/task-1").isEmpty(),
                "the half copy is taken away: nothing is left under the restore directory",
            )
        }

    /**
     * A planning that fails gives the copies it took back.
     *
     * The copies are taken one by one, and the planning can die in the middle
     * of them: a file that cannot be copied, or a coroutine that is cancelled.
     * The copies that were already taken belong to the account - they are the
     * only copy of a file the account had - so a planning that does not land
     * gives them back rather than leaving them behind.
     */
    @Test
    fun `a planning that fails gives the copies it took back`() =
        runTest {
            storage.saveBytes("task-1", "attachment-1", "the bytes of the first".encodeToByteArray(), "")
            storage.saveBytes("task-1", "attachment-2", "the bytes of the second".encodeToByteArray(), "")
            val failing =
                FailingCopyFileSystem(fs) { path ->
                    path.contains(".restore") && path.contains("attachment-2")
                }

            assertFailsWith<IOException> {
                planRestoreFiles(
                    failing.storage(),
                    payload("attachment-1", "attachment-2"),
                    bytesOf("attachment-1", "attachment-2"),
                    log,
                )
            }

            assertTrue(
                failing.listDir("/attachments/.restore/task-1").isEmpty(),
                "the copy the planning had already taken is given back",
            )
        }

    /**
     * A cleanup that fails is reported.
     *
     * A copy that dies halfway leaves half a file behind, and the half file
     * is taken away. A disk that refuses to take it away leaves the half file
     * there - and a half file that nobody is told about is a half file that
     * nobody will ever clean up.
     */
    @Test
    fun `a cleanup that fails is reported`() =
        runTest {
            storage.saveBytes("task-1", "attachment-1", "the bytes the account had".encodeToByteArray(), "")
            val failing = FailingCopyFileSystem(fs) { path -> path.contains(".restore") }
            val refusing = RefusingDeleteFileSystem(failing)
            val writer = CapturingLogWriter()

            val failure =
                assertFailsWith<IOException> {
                    planRestoreFiles(
                        AttachmentStorage(refusing, "/attachments", Logger(loggerConfigInit(writer), "restore-plan")),
                        payload("attachment-1"),
                        bytesOf("attachment-1"),
                        Logger(loggerConfigInit(writer), "restore-plan"),
                    )
                }

            assertTrue(
                failure.message?.contains("the disk gave up on") == true,
                "the failure the caller sees is the failure of the copy, not of the cleanup: " + failure.message,
            )

            assertTrue(
                writer.entries.any { entry ->
                    entry.severity == Severity.Warn && entry.message.contains("half file")
                },
                "the cleanup that failed is reported: a half file nobody hears about is a half file nobody cleans up",
            )
        }

    // ─── the fixture ───────────────────────────────────────────────────────────

    /** The row of an attachment of the archive. */
    private fun attachmentRow(id: String) =
        AttachmentDto(
            id = id,
            taskId = "task-1",
            type = "file",
            createdAt = 0L,
            updatedAt = 0L,
        )

    /** The payload of the archive, with the attachments it carries. */
    private fun payload(vararg attachmentIds: String) =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            attachments = attachmentIds.map { attachmentRow(it) },
        )

    /** The bytes the archive carries for its attachments. */
    private fun bytesOf(vararg attachmentIds: String) =
        attachmentIds
            .map { id -> id to ("the bytes of " + id).encodeToByteArray() }
            .associate { (id, bytes) -> (id + ".dat") to bytes }

    /**
     * A file system whose writes fail on the paths the test names.
     *
     * The write fails after one byte: a copy that dies in the middle is the
     * case this is here for, and a write that fails before the first byte
     * would leave nothing behind to clean up.
     */
    private class FailingCopyFileSystem(private val delegate: FileSystem, private val failsOn: (String) -> Boolean) :
        FileSystem by delegate {
        fun storage(): AttachmentStorage = AttachmentStorage(this, "/attachments")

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

    /**
     * A file system that refuses to delete anything.
     *
     * The disk that gives up on a file is the case the cleanup has to report:
     * the copy has already failed, and the half file it left is the evidence
     * that the cleanup did not work.
     */
    private class RefusingDeleteFileSystem(private val delegate: FileSystem) : FileSystem by delegate {
        override suspend fun delete(path: String): Boolean = throw IOException("the disk refuses to delete " + path)
    }

    /**
     * The log the test reads.
     *
     * A cleanup that fails and nobody hears about is a cleanup that did not
     * happen.
     */
    private class CapturingLogWriter : LogWriter() {
        /** One captured log entry. */
        data class Entry(val severity: Severity, val message: String, val tag: String)

        /** Everything the storage logged, in order. */
        val entries: MutableList<Entry> = mutableListOf()

        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            entries += Entry(severity, message, tag)
        }
    }
}
