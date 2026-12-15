package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ReadSnapshot
import com.singularity.todo.core.database.RoomReadSnapshot
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The bytes of the attachments, and the publication of the archive that holds them.
 *
 * ## What is at stake
 *
 * The rows of an attachment are read in the snapshot and its file is copied after
 * it, so the bytes that go into the archive are the bytes the file held when it
 * was copied. The archive says it holds an attachment, and the bytes have to be
 * the ones the row describes — otherwise the restore brings the row back and
 * leaves the file behind.
 *
 * What the check can prove depends on what the row says: a checksum proves the
 * identity of the bytes, a size says only how many there are. Both limits are
 * written down here, and so are the failures that must not publish anything:
 * a copy that dies half way, and an export that is cancelled.
 */
@Tag("fast")
class BackupExportAttachmentBytesTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val owner = UserId("attachment-bytes-user")

    private val fs = JvmFileSystem()

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * The bytes of an attachment are the bytes its row describes.
     *
     * The rows are read in the snapshot and the files are copied after it, so
     * a file that is rewritten in between carries bytes the row does not
     * describe. The archive says it holds an attachment and the bytes are not
     * that attachment's: the restore would bring the row back and leave the
     * file behind.
     */
    @Test
    fun `an attachment whose bytes changed while the export ran is refused and the previous archive stays`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes)
            val destPath = File(fixture.directory(), "previous-bytes.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            // The file is rewritten as the export copies it: the bytes that
            // go into the archive are not the bytes the row describes.
            val rewritten = "the bytes of another attachment".toByteArray()
            val second =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    codec =
                        MutatingCodec(JvmBackupCodec()) {
                            file.writeBytes(rewritten)
                        },
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )

            assertTrue(second.isFailure, "the export must refuse an archive whose bytes are not the row's")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(second.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("att-1") },
                "the refusal must name the attachment whose bytes are wrong: ${error.problems}",
            )
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a refused export",
            )
        }

    /**
     * A row without a checksum still says how many bytes its file has.
     *
     * The checksum is optional in the data — `AttachmentRepository` stores
     * `computeChecksum(localPath).getOrNull()` — so a row may carry a size
     * and no checksum. The size is then the verdict: a file that holds a
     * different number of bytes is not the file the row describes, and the
     * archive is refused.
     */
    @Test
    fun `an attachment without a checksum whose size changed is refused`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes, checksum = null)
            val destPath = File(fixture.directory(), "no-checksum-size.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            // The file is rewritten with bytes of another length: the row says
            // how many bytes the file has, and the file has other bytes now.
            val rewritten = "the bytes of another attachment, and they are longer".toByteArray()
            val second =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    codec =
                        MutatingCodec(JvmBackupCodec()) {
                            file.writeBytes(rewritten)
                        },
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )

            assertTrue(second.isFailure, "the export must refuse a file whose size is not the size the row says")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(second.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("att-1") },
                "the refusal must name the attachment whose size is wrong: ${error.problems}",
            )
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a refused export",
            )
        }

    /**
     * The limit of the check, written down as a test.
     *
     * A row without a checksum says how many bytes its file has and nothing
     * else. A file that was rewritten with bytes of the *same* length is a
     * file the size does not speak about: the check passes, and the archive
     * holds a file the row does not describe.
     *
     * This is the documented limit, not a promise: the identity of the bytes
     * is provable only with a checksum, and a row without one is a row the
     * export carries as it is. Refusing every such row would be a decision
     * about accounts without checksums — a product decision, not a rule of
     * the exporter — so the export says what it can prove and does not say
     * more than that.
     */
    @Test
    fun `an attachment without a checksum whose size did not change is exported`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes, checksum = null)
            val destPath = File(fixture.directory(), "no-checksum-same-size.zip").absolutePath

            // The file is rewritten with bytes of the same length: the size
            // check has nothing to say about them.
            val rewritten = "THE BYTES OF THE ATTACHMENT".toByteArray()
            assertEquals(bytes.size, rewritten.size, "the rewrite must keep the size the row says")

            val exported =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    codec =
                        MutatingCodec(JvmBackupCodec()) {
                            file.writeBytes(rewritten)
                        },
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )

            assertTrue(
                exported.isSuccess,
                "the export must not refuse a file whose size is the size the row says: ${exported.exceptionOrNull()}",
            )
            val read = JvmBackupCodec().import(destPath, fs).getOrThrow()
            assertContentEquals(
                rewritten,
                read.attachments.getValue("att-1.dat"),
                "the size check cannot see the change: the archive holds the bytes that were on the disk",
            )
        }

    /**
     * A copy that fails leaves the archive that was there before.
     *
     * The archive is written under a temporary name and moved over the
     * destination only once it is whole, so a copy that dies half way leaves
     * the destination alone — and the half-written archive is deleted, so it
     * is not the newest file in the directory and the next push does not
     * upload it as a backup.
     */
    @Test
    fun `a copy that fails leaves the previous archive where it was`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes)
            val destPath = File(fixture.directory(), "failed-copy.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            val second =
                exporter(db = db, snapshot = RoomReadSnapshot(db), codec = FailingCodec()).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )

            assertTrue(second.isFailure, "the export must fail when the copy fails")
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a failed copy",
            )
            assertFalse(
                File("$destPath.tmp").exists(),
                "the half-written archive must not be left behind",
            )
        }

    /**
     * A cancelled export leaves nothing behind.
     *
     * A cancellation is not a failure that can be reported as a success: the
     * export stops where it is, and the archive that was there before stays
     * there. The half-written archive is deleted even though the export was
     * cancelled — the cleanup is not cut short by the cancellation it is
     * handling.
     */
    @Test
    fun `an export that is cancelled leaves the previous archive and no half-written one`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes)
            val destPath = File(fixture.directory(), "cancelled.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            val copying = CompletableDeferred<Unit>()
            var caught: Throwable? = null
            val job =
                launch {
                    try {
                        exporter(
                            db = db,
                            snapshot = RoomReadSnapshot(db),
                            codec = CancellingCodec(JvmBackupCodec(), copying),
                        ).export(
                            exportOptions {
                                userId = owner
                                this.destPath = destPath
                                includeAttachments = true
                            },
                        )
                    } catch (cancelled: CancellationException) {
                        caught = cancelled
                    }
                }
            // The export is copying when the cancellation comes: the wait is on
            // the copy itself, so the test needs no timer and no delay.
            copying.await()
            job.cancelAndJoin()

            assertNotNull(caught, "a cancelled export must not be a successful one")
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a cancelled export",
            )
            assertFalse(
                File("$destPath.tmp").exists(),
                "the half-written archive must not be left behind by a cancelled export",
            )
        }

    // ── the harness ───────────────────────────────────────────────────────────

    /**
     * An attachment whose bytes are not the ones its row names stops the
     * publication — and the document is not touched at all.
     *
     * The archive is staged in the app's own storage first, so the refusal
     * happens while the archive is still there: the document is never opened,
     * and the person is left with the export that failed rather than with a
     * document that holds an archive nobody checked.
     */
    @Test
    fun `an attachment whose bytes changed is refused and no document is published`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes)
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")

            val rewritten = "the bytes of another attachment".toByteArray()
            val result =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    codec = MutatingCodec(JvmBackupCodec()) { file.writeBytes(rewritten) },
                    fileSystem = saf,
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = document
                        includeAttachments = true
                    },
                )

            assertTrue(result.isFailure, "the export must refuse an archive whose bytes are not the row's")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(result.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("att-1") },
                "the refusal must name the attachment whose bytes are wrong: ${error.problems}",
            )
            assertContentEquals(
                ByteArray(0),
                saf.bytesOf(document),
                "the document must not hold a byte when the archive was refused",
            )
            assertFalse(
                saf.events.contains("open-write:$document"),
                "the document must not be opened when the archive was refused: ${saf.events}",
            )
        }

    /**
     * A file that was not read to its end stops the publication.
     *
     * The copy of the attachment stops before the file's end: the file has no
     * digest, and an archive that says it holds a file nobody compared with
     * anything is refused — before the document is opened.
     */
    @Test
    fun `an attachment that was not read to its end is refused and no document is published`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAttachment(db, file, bytes)
            val saf = FakeSafFileSystem()
            val document = saf.newDocument("backup.zip")

            val result =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    codec = UnreadAttachmentCodec(),
                    fileSystem = saf,
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = document
                        includeAttachments = true
                    },
                )

            assertTrue(result.isFailure, "the export must refuse an archive whose file was not read")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(result.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("was not read to its end") },
                "the refusal must name the file that was not read: ${error.problems}",
            )
            assertContentEquals(
                ByteArray(0),
                saf.bytesOf(document),
                "the document must not hold a byte when the archive was refused",
            )
            assertFalse(
                saf.events.contains("open-write:$document"),
                "the document must not be opened when the archive was refused: ${saf.events}",
            )
        }

    /** The exporter, reading the account of [db]. */
    private fun exporter(
        db: AppDatabase,
        snapshot: ReadSnapshot,
        codec: BackupCodec = JvmBackupCodec(),
        fileSystem: FileSystem = fs,
    ): BackupExporter =
        BackupExporter(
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
            snapshot = snapshot,
            codec = codec,
            clock = Clock.System,
            fs = fileSystem,
            cursors = BackupCursorStore(fs = fileSystem, dir = File(fixture.directory(), "cursor").absolutePath),
            backupDir = fixture.directory().absolutePath,
        )

    /** A task and the attachment that hangs off it. */
    private suspend fun seedAttachment(
        db: AppDatabase,
        file: File,
        bytes: ByteArray,
        checksum: String? = BackupDomain.sha256Hex(bytes),
    ) {
        db.taskDao().upsert(task("task-1"))
        db.attachmentDao().upsert(
            AttachmentEntity(
                id = "att-1",
                taskId = "task-1",
                userId = owner.value,
                type = "File",
                title = file.name,
                localPath = file.absolutePath,
                fileSizeBytes = bytes.size.toLong(),
                mimeType = "text/plain",
                checksum = checksum,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
    }

    /** The task, as the database holds it. */
    private fun task(id: String) =
        TaskEntity(
            id = id,
            title = id,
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
