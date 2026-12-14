package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The export writes an archive, or nothing.
 *
 * ## What is at stake
 *
 * A backup directory is scanned for `.zip` files, and the newest one is what the
 * next scheduled push uploads. A file that is only half written looks exactly
 * like a backup to that scan — and it is the newest one, because it was written
 * last. So an export that fails half way used to leave behind the very file the
 * next push would seal into the cloud bucket as the person's newest backup.
 *
 * The archive is therefore written under a temporary name and moved into place
 * only when it is whole.
 */
@Tag("fast")
class BackupExportAtomicityTest {
    /**
     * How many bytes the copy hands over at a time in the cancellation test.
     *
     * The real copy reads the archive in the codec's own chunks, and a small
     * archive fits in one of them. The test needs an archive that is copied
     * in several, so the fake makes every read this short.
     */
    private companion object {
        const val CHUNK_BYTES = 256
    }

    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-atomic-").toFile() }
    private val tempDir: File by tempDirLazy

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    private val fs = JvmFileSystem()

    private val db = FakeAppDatabase()

    private val owner = UserId("atomic-user")

    private val backupDir: String get() = File(tempDir, "backups").absolutePath

    private fun exporter(
        fileSystem: FileSystem = fs,
        codec: BackupCodec = JvmBackupCodec(),
    ) = BackupExporter(
        taskDao = db.taskDao(),
        noteDao = db.noteDao(),
        projectDao = db.projectDao(),
        tagDao = db.tagDao(),
        reminderDao = db.reminderDao(),
        projectReminderDao = db.projectReminderDao(),
        checklistDao = db.checklistDao(),
        tagGroupDao = db.tagGroupDao(),
        projectTagGroupDao = db.projectInheritedTagGroupDao(),
        savedSearchDao = db.savedSearchDao(),
        timeEntryDao = db.timeEntryDao(),
        profileDao = db.profileDao(),
        attachmentDao = db.attachmentDao(),
        annotationDao = db.annotationDao(),
        agendaViewDao = db.agendaViewDao(),
        chatConversationDao = db.chatConversationDao(),
        chatMessageDao = db.chatMessageDao(),
        snapshot = FakeReadSnapshot(),
        codec = codec,
        clock = Clock.System,
        fs = fileSystem,
        cursors = BackupCursorStore(fs = fileSystem, dir = File(tempDir, "cursor").absolutePath),
        backupDir = backupDir,
    )

    /**
     * A failed export leaves no archive behind.
     *
     * The attachment is named by a path that is not on the disk, so the codec
     * fails while it is copying the file into the archive. The archive must be
     * gone afterwards: a `.zip` in the backup directory is a file the next
     * scheduled push would upload as the newest backup.
     */
    @Test
    fun `a failed export leaves no archive in the backup directory`() =
        runTest {
            db.attachmentDao().upsert(
                AttachmentEntity(
                    id = "missing-attachment",
                    taskId = "task-1",
                    userId = owner.value,
                    type = "File",
                    title = "gone.dat",
                    localPath = File(tempDir, "not-there.dat").absolutePath,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )

            val destPath = "$backupDir/atomic.zip"
            val result =
                exporter().export(
                    ExportOptions(userId = owner, destPath = destPath, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail: the attachment is not on the disk")
            assertFalse(
                File(destPath).exists(),
                "the failed export left an archive behind, and the next push would upload it",
            )
            assertEquals(
                emptyList(),
                File(backupDir).listFiles()?.toList().orEmpty(),
                "the backup directory must hold no file at all after a failed export",
            )
        }

    /** A successful export leaves the archive — and nothing else. */
    @Test
    fun `a successful export leaves the archive and no temporary file`() =
        runTest {
            val destPath = "$backupDir/whole.zip"
            val result =
                exporter().export(
                    ExportOptions(userId = owner, destPath = destPath, includeAttachments = true),
                )

            assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
            assertTrue(File(destPath).isFile, "the archive was not written")
            assertEquals(
                listOf("whole.zip"),
                File(backupDir).listFiles()?.map { it.name }.orEmpty(),
                "the backup directory must hold the archive and nothing else",
            )
        }

    /**
     * A file destination is replaced only when the new archive is whole.
     *
     * The archive is written under a temporary sibling and moved over the
     * destination only once it is whole, so a copy that dies half way leaves
     * the destination exactly as it was — the old archive, and no litter
     * beside it.
     */
    @Test
    fun `a file destination keeps its old bytes until the new archive is whole`() =
        runTest {
            val destPath = "$backupDir/replaced.zip"
            val first =
                exporter().export(
                    ExportOptions(userId = owner, destPath = destPath, includeAttachments = true),
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            val second =
                exporter(fs, FailingCodec()).export(
                    ExportOptions(userId = owner, destPath = destPath, includeAttachments = true),
                )

            assertTrue(second.isFailure, "the export must fail when the copy fails")
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the destination must keep the archive that was there before",
            )
            assertFalse(
                File("$destPath.tmp").exists(),
                "the half-written archive must be gone",
            )
        }

    /**
     * A destination the person picked on Android is a document, not a file.
     *
     * The Android file saver hands back a `content://` URI of a document it
     * has just made. There is no sibling to write a temporary file next to and
     * no rename to make, so the archive is staged in the app's own storage,
     * checked there, and copied into the document afterwards — and the staged
     * file is gone once the copy is done.
     */
    @Test
    fun `a document destination is staged and published, and the staged file is gone afterwards`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
            assertEquals(
                listOf(document),
                saf.events
                    .filter { it.startsWith("open-write:content:") }
                    .map { it.removePrefix("open-write:") },
                "the document must be the only document the export wrote into",
            )
            assertEquals(
                1,
                saf.writtenFiles.size,
                "the archive must be staged in exactly one file",
            )
            assertFalse(
                File(saf.writtenFiles.keys.single()).exists(),
                "the staged archive must be gone once the document holds it",
            )
        }

    /**
     * The document is touched only after the staged archive is whole.
     *
     * The staging is what protects the document: an archive that is still
     * being written, or that has not been checked, must not reach the
     * document at all. The order is the promise, so the test watches it —
     * and it watches every way the export touches the document, not only the
     * write: the emptiness check reads the document too, and it must happen
     * after the archive is whole, not before.
     */
    @Test
    fun `the document is touched only after the staged archive is whole`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
            // The staged archive is the first write that is closed, and it is
            // a local file — its path ends in the temporary suffix, not in
            // the document's URI.
            val staged = saf.events.indexOfFirst { it.startsWith("close-write:") && !it.endsWith(document) }
            val published = saf.events.indexOf("open-write:$document")
            val touched = saf.events.indexOfFirst { it.endsWith(document) }
            assertTrue(staged >= 0, "the archive must be staged: ${saf.events}")
            assertTrue(
                touched > staged,
                "the document must not be touched before the staged archive is whole: ${saf.events}",
            )
            assertTrue(
                published > staged,
                "the document must be written only after the staged archive is whole: ${saf.events}",
            )
        }

    /**
     * The document holds the archive that was staged, byte for byte.
     *
     * The staged archive is copied in pieces, so the copy is what could lose
     * or reorder bytes — and the document must hold exactly what was checked.
     */
    @Test
    fun `the document holds the exact bytes of the staged archive`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
            assertContentEquals(
                saf.stagedArchive(),
                saf.bytesOf(document),
                "the document must hold exactly the bytes that were staged and checked",
            )
        }

    /**
     * A staged archive that cannot be written leaves the document alone.
     *
     * The disk that holds the staging fills up before the document is even
     * opened: there is nothing to publish, and the document that is there is
     * untouched.
     */
    @Test
    fun `a staging failure leaves the document untouched`() =
        runTest {
            val saf = FakeSafFileSystem().apply { failNextLocalWrite = true }
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the staging write fails")
            assertContentEquals(
                ByteArray(0),
                saf.bytesOf(document),
                "the document must not hold a byte when the archive was never staged",
            )
            assertFalse(
                saf.events.contains("open-write:$document"),
                "the document must not be opened when the archive was never staged: ${saf.events}",
            )
        }

    /**
     * A copy that fails leaves the document that was there before alone.
     *
     * The copy into a provider's document is not atomic, and it is not
     * claimed to be: what must hold is that the document that was there
     * before — the previous export's archive — is not the one that is written,
     * and that it stays byte for byte as it was.
     */
    @Test
    fun `a failed publication leaves the previous document byte for byte unchanged`() =
        runTest {
            val saf = FakeSafFileSystem()
            val previous = saf.newDocument("backup.zip")
            val first =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = previous, includeAttachments = true),
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = saf.bytesOf(previous)

            val next = saf.newDocument("backup.zip")
            saf.failDocumentWriteAfterBytes = 0
            val second =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = next, includeAttachments = true),
                )

            assertTrue(second.isFailure, "the export must fail when the copy into the document fails")
            assertContentEquals(
                before,
                saf.bytesOf(previous),
                "the document that was there before must survive a failed publication byte for byte",
            )
        }

    /**
     * The same name twice is two documents, and the first one is not touched.
     *
     * The provider owns the name: a name that is taken becomes another
     * document, not a replacement of the first. So the second export goes
     * into its own document, and the archive of the first export is still
     * there, whole.
     */
    @Test
    fun `a repeated export publishes a new document and leaves the previous one alone`() =
        runTest {
            val saf = FakeSafFileSystem()
            val first = saf.newDocument("backup.zip")
            val firstResult =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = first, includeAttachments = true),
                )
            assertTrue(firstResult.isSuccess, "the first export failed: ${firstResult.exceptionOrNull()}")
            val before = saf.bytesOf(first)
            val eventsBefore = saf.events.size

            val second = saf.newDocument("backup.zip")
            val secondResult =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = second, includeAttachments = true),
                )

            assertTrue(secondResult.isSuccess, "the second export failed: ${secondResult.exceptionOrNull()}")
            assertTrue(first != second, "the provider must make another document for the same name")
            assertContentEquals(
                before,
                saf.bytesOf(first),
                "the document of the first export must not be touched by the second one",
            )
            assertFalse(
                saf.events.drop(eventsBefore).contains("open-write:$first"),
                "the second export must not write into the document of the first one: ${saf.events}",
            )
            assertTrue(
                saf.bytesOf(second).isNotEmpty(),
                "the second export must publish its archive into its own document",
            )
        }

    /**
     * A document that already holds bytes is somebody's file.
     *
     * The export publishes into a document that is new. A document that is
     * already there is refused — and the refusal leaves it exactly as it was.
     */
    @Test
    fun `a document that already holds bytes is refused and left alone`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            saf.writeBytes(document, "somebody else's archive".toByteArray())
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must refuse a document that already holds bytes")
            assertIs<BackupStorageError.DestinationNotEmpty>(result.exceptionOrNull())
            assertContentEquals(
                "somebody else's archive".toByteArray(),
                saf.bytesOf(document),
                "the document that was there before must not be touched",
            )
            assertFalse(
                File(saf.writtenFiles.keys.single()).exists(),
                "the staged archive must be gone after the refusal: it is litter either way",
            )
        }

    /**
     * A document that holds bytes is refused even when the provider does not
     * report its size.
     *
     * A provider that does not report a size answers 0 for a document it
     * knows nothing about — and 0 is what an empty document answers too. The
     * export opens a document for writing with a truncating mode, so a
     * document it cannot see the size of must be asked for its bytes: an
     * archive that was there before must not be truncated away.
     */
    @Test
    fun `a document that holds bytes is refused when the provider does not report its size`() =
        runTest {
            val saf = FakeSafFileSystem().apply { reportDocumentSize = false }
            val document = saf.newDocument("backup.zip")
            saf.writeBytes(document, "somebody else's archive".toByteArray())
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must refuse a document that already holds bytes")
            assertIs<BackupStorageError.DestinationNotEmpty>(result.exceptionOrNull())
            assertContentEquals(
                "somebody else's archive".toByteArray(),
                saf.bytesOf(document),
                "the document that was there before must not be truncated away",
            )
            assertFalse(
                saf.events.contains("open-write:$document"),
                "the document must not be opened for writing: ${saf.events}",
            )
        }

    /**
     * A document the export never opened is not taken away.
     *
     * The provider refuses to open the document for writing, so the export
     * never wrote a byte into it — and a document it did not touch is not its
     * to delete.
     */
    @Test
    fun `a document that cannot be opened is not deleted`() =
        runTest {
            val saf = FakeSafFileSystem().apply { failDocumentOpen = true }
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the document cannot be opened")
            assertEquals(
                emptyList(),
                saf.deleteAttempts,
                "a document the export never opened must not be deleted",
            )
            assertTrue(saf.has(document), "the document must be left where it was")
        }

    /**
     * A half-written document is taken away when the provider allows it.
     *
     * The document was new, and the copy left it half written: the export
     * takes it away, so the person is not left with a file that looks like a
     * backup and is not one.
     */
    @Test
    fun `a partial document is deleted when the provider allows it`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            saf.failDocumentWriteAfterBytes = 0
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the copy into the document fails")
            assertEquals(
                listOf(document),
                saf.deleteAttempts,
                "the half-written document must be taken away",
            )
            assertFalse(saf.has(document), "the half-written document must be gone")
        }

    /**
     * A close that fails fails the export.
     *
     * The close is what makes the bytes real: the last piece of the archive
     * is still in the provider's buffer until the stream is closed. A
     * provider that fails the close may have left a truncated archive in the
     * document, and the export must say so instead of reporting "Backup
     * created" — and the document it wrote into is taken away, when the
     * provider allows it.
     */
    @Test
    fun `a close that fails fails the export and takes the half written document away`() =
        runTest {
            val saf = FakeSafFileSystem().apply { failDocumentClose = true }
            val document = saf.newDocument("backup.zip")
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the close of the document fails")
            val failure = result.exceptionOrNull()
            assertIs<IOException>(failure)
            assertEquals(
                "the provider refuses to close the document",
                failure.message,
                "the export must report the failure of the close, not some other one",
            )
            assertEquals(
                listOf(document),
                saf.deleteAttempts,
                "the document that may hold a truncated archive must be taken away",
            )
            assertFalse(saf.has(document), "the document must not be left holding a truncated archive")
        }

    /**
     * A close that fails while the copy already failed does not replace the
     * failure of the copy.
     *
     * Two failures happened, and the export reports the first one: the copy
     * is what went wrong, and the close is what the cleanup had to deal with
     * afterwards.
     */
    @Test
    fun `a close that fails after a failed copy does not replace the failure of the copy`() =
        runTest {
            val saf = FakeSafFileSystem().apply { failDocumentClose = true }
            val document = saf.newDocument("backup.zip")
            saf.failDocumentWriteAfterBytes = 0
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the copy into the document fails")
            val failure = result.exceptionOrNull()
            assertIs<IOException>(failure)
            assertEquals(
                "the provider refuses the write",
                failure.message,
                "the failure of the copy must not be replaced by the failure of the close",
            )
        }

    /**
     * A provider that does not let a document go keeps it — and the export
     * still fails with the failure that actually happened.
     *
     * The cleanup is attempted, not promised: a provider that refuses the
     * deletion leaves the half-written document where it is, and the failure
     * of the cleanup does not replace the failure of the copy.
     */
    @Test
    fun `a partial document stays when the provider refuses the deletion`() =
        runTest {
            val saf = FakeSafFileSystem().apply { documentDeletionSupported = false }
            val document = saf.newDocument("backup.zip")
            saf.failDocumentWriteAfterBytes = 0
            val result =
                exporter(saf).export(
                    ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                )

            assertTrue(result.isFailure, "the export must fail when the copy into the document fails")
            assertEquals(
                listOf(document),
                saf.deleteAttempts,
                "the cleanup must be attempted even when the provider may refuse it",
            )
            assertTrue(saf.has(document), "the document must stay where the provider left it")
            assertIsNot<BackupStorageError.DestinationNotEmpty>(
                result.exceptionOrNull(),
                "the failure of the cleanup must not replace the failure of the copy",
            )
        }

    /**
     * A cancelled export leaves no staged file and opens no document.
     *
     * The staging file is litter once the export is over, cancelled or not,
     * and the cleanup is not cut short by the cancellation it is handling.
     */
    @Test
    fun `a cancelled export removes the staged file and touches no document`() =
        runTest {
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")
            val copying = CompletableDeferred<Unit>()
            var caught: Throwable? = null
            val job =
                launch {
                    try {
                        exporter(saf, CancellingCodec(JvmBackupCodec(), copying)).export(
                            ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                        )
                    } catch (cancelled: CancellationException) {
                        caught = cancelled
                    }
                }
            copying.await()
            job.cancelAndJoin()

            assertNotNull(caught, "a cancelled export must not be a successful one")
            assertEquals(
                1,
                saf.writtenFiles.size,
                "the archive must have been staged before the cancellation",
            )
            assertFalse(
                File(saf.writtenFiles.keys.single()).exists(),
                "the staged archive must be gone after a cancelled export",
            )
            assertFalse(
                saf.events.contains("open-write:$document"),
                "the document must not be opened by a cancelled export: ${saf.events}",
            )
        }

    /**
     * A cancelled publication stops copying and takes the document away.
     *
     * The copy of the staged archive into a provider's document is a long
     * operation on somebody else's storage, and the person must be able to
     * stop it: the copy checks the cancellation between two chunks, so the
     * export does not go on writing an archive into a document nobody is
     * waiting for anymore.
     *
     * The cancel lands after the first chunk has been written, and the test
     * watches three things: the copy wrote no second chunk, the half-written
     * document was taken away (the publication never finished, so the
     * document is not left behind), and the staged archive is gone.
     *
     * The cancel is deterministic: the fake signals it from the write of the
     * first chunk — no sleep, no timer.
     */
    @Test
    fun `a cancelled publication stops copying and takes the half written document away`() =
        runTest {
            db.taskDao().upsert(task("t-1", "a task long enough to be copied in pieces"))
            val saf = FakeSafFileSystem().apply { localReadChunkBytes = CHUNK_BYTES }
            val document = saf.newDocument("backup.zip")
            val firstChunk = CompletableDeferred<Unit>()
            var caught: Throwable? = null
            var job: Job? = null
            saf.onDocumentWrite = { written ->
                if (written == CHUNK_BYTES && !firstChunk.isCompleted) {
                    firstChunk.complete(Unit)
                    job?.cancel()
                }
            }

            job =
                launch {
                    try {
                        exporter(saf).export(
                            ExportOptions(userId = owner, destPath = document, includeAttachments = true),
                        )
                    } catch (cancelled: CancellationException) {
                        caught = cancelled
                    }
                }
            firstChunk.await()
            job.cancelAndJoin()

            assertNotNull(caught, "a cancelled publication must not be a successful one")
            assertIs<CancellationException>(caught)
            assertTrue(
                saf.writtenFiles.values
                    .single()
                    .size > CHUNK_BYTES,
                "the archive must be copied in more than one chunk for this test to mean anything",
            )
            assertEquals(
                1,
                saf.documentWrites.size,
                "the copy must stop at the chunk the cancellation landed on: ${saf.documentWrites}",
            )
            assertEquals(
                listOf(document),
                saf.deleteAttempts,
                "the document the cancelled copy left half written must be taken away",
            )
            assertFalse(saf.has(document), "the document must not be left holding half an archive")
            assertFalse(
                File(saf.writtenFiles.keys.single()).exists(),
                "the staged archive must be gone after the cancellation",
            )
        }

    /**
     * A change that cannot be written leaves the previous one intact.
     *
     * The change that follows the snapshot is written under a temporary name
     * and moved over the real one, so a write that fails half way — a disk that
     * fills up — must leave the previous change as it was. Half a change is a
     * change that cannot be read, and a change that cannot be read costs the
     * chain.
     */
    @Test
    fun `a failed change write leaves the previous change intact`() =
        runTest {
            val destPath = "$backupDir/chain.zip"
            db.taskDao().upsert(task("t-1", "before"))
            exporter().export(ExportOptions(userId = owner, destPath = destPath))
            db.taskDao().upsert(task("t-1", "after"))
            exporter().export(ExportOptions(userId = owner, destPath = destPath))
            val change = File("$destPath.delta").readBytes()
            assertTrue(change.isNotEmpty(), "the second export must have written a change")

            db.taskDao().upsert(task("t-1", "later"))
            val result =
                exporter(failingChangeWrites(fs)).export(
                    ExportOptions(userId = owner, destPath = destPath),
                )

            assertTrue(result.isFailure, "the export must fail: the change cannot be written")
            assertContentEquals(
                change,
                File("$destPath.delta").readBytes(),
                "the previous change must survive a failed write",
            )
            assertFalse(
                File("$destPath.delta.tmp").exists(),
                "the failed change must leave no litter behind",
            )
        }

    /**
     * A filesystem whose change writes fail.
     *
     * The change goes through a temporary file, so the failure is injected
     * there: that is the write that would have left half a change behind.
     */
    private fun failingChangeWrites(delegate: FileSystem): FileSystem =
        object : FileSystem by delegate {
            override suspend fun writeBytes(
                path: String,
                data: ByteArray,
            ) {
                if (path.endsWith(".delta.tmp")) {
                    throw IllegalStateException("the disk is full")
                }
                delegate.writeBytes(path, data)
            }
        }

    /** The task, as the database holds it. */
    private fun task(
        id: String,
        title: String,
    ) = TaskEntity(
        id = id,
        title = title,
        description = null,
        projectId = null,
        dueDate = null,
        dueTime = null,
        startDate = null,
        startTime = null,
        endDate = null,
        endTime = null,
        accentColor = null,
        emoji = null,
        completedAt = null,
        archivedAt = null,
        createdAt = 1L,
        updatedAt = 1L,
        userId = owner.value,
    )
}
