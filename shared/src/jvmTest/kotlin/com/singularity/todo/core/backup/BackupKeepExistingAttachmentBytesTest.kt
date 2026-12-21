package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The bytes of an attachment the account already holds.
 *
 * ## What is at stake
 *
 * A row is not a file. The account holds an attachment twice: as a row that
 * says which file it is, and as the bytes of the file itself. A restore that
 * keeps the rows the account has has to keep *both* halves — a kept row whose
 * bytes were replaced by the archive's would leave the account with a row
 * that points at a file it never had.
 *
 * Two cases are pinned here, because they can break apart:
 *
 * - The archive carries the same attachment id with different bytes. The
 *   account's file must survive: the restore keeps the row, so it must not
 *   write the file either.
 * - The archive's bytes for that attachment are damaged. The account's file
 *   must survive, and the report must not call the attachment missing: the
 *   account holds it, and nothing was lost.
 *
 * The third case is about the reserve: a restore takes a copy of every file
 * it is about to write over, and a file it is not going to write over needs
 * no copy. A copy that fails is fatal - for a file that is really written
 * over. For a file of a kept row it is a failure over nothing.
 */
@Tag("slow")
@Tag("slow:data")
class BackupKeepExistingAttachmentBytesTest {
    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-keep-attachment-").toFile() }
    private val tempDir: File by tempDirLazy

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    private val fs = JvmFileSystem()
    private val sourceDb = FakeAppDatabase()
    private val targetDb = FakeAppDatabase()
    private val owner = UserId("keep-attachment-owner")
    private val attachmentDir: String get() = File(tempDir, "attachments").absolutePath
    private val storage get() = AttachmentStorage(fs, attachmentDir)

    /** The file the account holds, at the path the storage computes for it. */
    private val accountFile: File get() = File(storage.localPathFor("task-1", "att-1", "plain"))

    /** The bytes the account holds. */
    private val accountBytes = "the bytes the account already had".toByteArray()

    /** The bytes the archive carries for the same attachment. */
    private val archiveBytes = "the bytes the archive carries".toByteArray()

    @Test
    fun `a kept attachment keeps the account's bytes and the account's file`() =
        runTest {
            seedAccount()
            val archive = archiveWithTheSameAttachment()

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = archive.absolutePath,
                        targetUserId = owner,
                        keepExistingRows = true,
                    ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                String(accountBytes),
                accountFile.readText(),
                "the file the account had must survive a restore that keeps its rows",
            )
            val row = targetDb.attachmentDao().getById("att-1", owner.value)
            assertEquals(
                accountFile.absolutePath,
                row?.localPath,
                "the kept row must still point at the file the account had",
            )
            assertEquals(
                1,
                restored.getOrThrow().keptEntityCounts.attachments,
                "the attachment the account held must be reported as kept",
            )
        }

    @Test
    fun `a kept attachment whose archive bytes are damaged keeps the account's bytes`() =
        runTest {
            seedAccount()
            val archive = archiveWithTheSameAttachment()
            val damaged = File(tempDir, "damaged.zip")
            truncateAttachmentEntry(archive, damaged)

            val restored =
                importer().import(
                    ImportOptions(
                        sourcePath = damaged.absolutePath,
                        targetUserId = owner,
                        keepExistingRows = true,
                    ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                String(accountBytes),
                accountFile.readText(),
                "damaged bytes in the archive must not replace the file the account had",
            )
            val result = restored.getOrThrow()
            assertEquals(
                emptyList(),
                result.missingAttachmentIds,
                "the account holds the attachment: nothing is missing, and a kept row is not a lost file",
            )
            assertEquals(
                0,
                result.restoredAttachmentCount,
                "the archive's file was not restored — the account's own file was kept",
            )
            assertEquals(
                1,
                result.keptEntityCounts.attachments,
                "the attachment the account held must be reported as kept",
            )
        }

    /**
     * A kept attachment is not reserved, so a copy that fails is not a failure
     * of the restore.
     *
     * The restore takes a copy of every file it is about to write over, and
     * the copy is what lets it put the account's file back when the restore
     * does not land. A file of a row the account keeps is not written at all:
     * the row stays, its `localPath` stays, and the bytes on the disk stay.
     *
     * So there is nothing to take a copy of, and a disk that refuses the copy
     * has nothing to say about this restore. A restore that fails here fails
     * over a file it was never going to touch.
     */
    @Test
    fun `a kept attachment is not reserved and a failing copy does not fail the restore`() =
        runTest {
            seedAccount()
            val archive = archiveWithTheSameAttachment()

            val restored =
                importer(failingRestoreCopies()).import(
                    ImportOptions(
                        sourcePath = archive.absolutePath,
                        targetUserId = owner,
                        keepExistingRows = true,
                    ),
                )
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                String(accountBytes),
                accountFile.readText(),
                "the file the account had must survive a restore that keeps its rows",
            )
            val row = targetDb.attachmentDao().getById("att-1", owner.value)
            assertEquals(
                accountFile.absolutePath,
                row?.localPath,
                "the kept row must still point at the file the account had",
            )
            assertEquals(
                1,
                restored.getOrThrow().keptEntityCounts.attachments,
                "the attachment the account held must be reported as kept",
            )
        }

    /**
     * A file that is really written over is still reserved, and a copy that
     * fails there is still fatal.
     *
     * The exclusion is about the rows the account keeps, and about nothing
     * else: a file of an attachment the account does not hold is written over
     * by the restore, so the copy that lets the restore put the old file back
     * is still needed - and a disk that refuses the copy is still a reason
     * for the restore not to happen.
     */
    @Test
    fun `a file that is really overwritten is still reserved and a failing copy fails the restore`() =
        runTest {
            seedAccount()
            // A file of an attachment the account does not hold: nothing points
            // at it, and the restore will write over it.
            val stray = File(storage.localPathFor("task-1", "att-2", "plain"))
            stray.parentFile.mkdirs()
            stray.writeBytes("the bytes of a file nobody points at".toByteArray())
            val archive = archiveWith("att-1" to archiveBytes, "att-2" to archiveBytes)

            val restored =
                importer(failingRestoreCopies()).import(
                    ImportOptions(
                        sourcePath = archive.absolutePath,
                        targetUserId = owner,
                        keepExistingRows = true,
                    ),
                )
            assertTrue(
                restored.isFailure,
                "the restore must fail: the file it would write over could not be reserved",
            )
            assertTrue(
                failureText(restored.exceptionOrNull()).contains("att-2"),
                "the failure is the one of the file that is really written over: " +
                    failureText(restored.exceptionOrNull()),
            )
        }

    /** The message of a failure, and the messages of the failures under it. */
    private fun failureText(error: Throwable?): String {
        val texts = mutableListOf<String>()
        var current = error
        while (current != null) {
            texts += current.message.orEmpty()
            current = current.cause
        }
        return texts.joinToString(" | ")
    }

    /** The account's attachment: the row and the file it points at. */
    private suspend fun seedAccount() {
        accountFile.parentFile.mkdirs()
        accountFile.writeBytes(accountBytes)
        targetDb.attachmentDao().upsert(
            AttachmentEntity(
                id = "att-1",
                taskId = "task-1",
                userId = owner.value,
                type = "File",
                title = "note.txt",
                localPath = accountFile.absolutePath,
                fileSizeBytes = accountBytes.size.toLong(),
                mimeType = "text/plain",
                checksum = BackupDomain.sha256Hex(accountBytes),
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
    }

    /** The archive that carries the same attachment id, with the archive's own bytes. */
    private suspend fun archiveWithTheSameAttachment(): File = archiveWith("att-1" to archiveBytes)

    /** The archive that carries the attachments it is given, with their own bytes. */
    private suspend fun archiveWith(vararg attachments: Pair<String, ByteArray>): File {
        for ((id, bytes) in attachments) {
            val source = File(tempDir, "source-$id.dat")
            source.parentFile.mkdirs()
            source.writeBytes(bytes)
            sourceDb.attachmentDao().upsert(
                AttachmentEntity(
                    id = id,
                    taskId = "task-1",
                    userId = owner.value,
                    type = "File",
                    title = "note.txt",
                    localPath = source.absolutePath,
                    fileSizeBytes = bytes.size.toLong(),
                    mimeType = "text/plain",
                    checksum = BackupDomain.sha256Hex(bytes),
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
        }
        val archive = File(tempDir, "archive.zip")
        val exported =
            exporter().export(
                ExportOptions(userId = owner, destPath = archive.absolutePath, includeAttachments = true),
            )
        assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")
        return archive
    }

    /** Copies the archive, halving the bytes of every attachment entry. */
    private fun truncateAttachmentEntry(
        source: File,
        target: File,
    ) {
        ZipInputStream(source.inputStream()).use { zis ->
            ZipOutputStream(target.outputStream()).use { zos ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val bytes = zis.readBytes()
                    val data =
                        if (entry.name.startsWith(BackupFormat.DIR_ATTACHMENTS)) {
                            bytes.copyOf(bytes.size / 2)
                        } else {
                            bytes
                        }
                    zos.putNextEntry(ZipEntry(entry.name))
                    zos.write(data)
                    zos.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
    }

    /** The exporter, writing the archive under test. */
    private fun exporter() =
        BackupExporter(
            taskDao = sourceDb.taskDao(),
            noteDao = sourceDb.noteDao(),
            projectDao = sourceDb.projectDao(),
            tagDao = sourceDb.tagDao(),
            reminderDao = sourceDb.reminderDao(),
            projectReminderDao = sourceDb.projectReminderDao(),
            checklistDao = sourceDb.checklistDao(),
            tagGroupDao = sourceDb.tagGroupDao(),
            projectTagGroupDao = sourceDb.projectInheritedTagGroupDao(),
            savedSearchDao = sourceDb.savedSearchDao(),
            timeEntryDao = sourceDb.timeEntryDao(),
            profileDao = sourceDb.profileDao(),
            attachmentDao = sourceDb.attachmentDao(),
            annotationDao = sourceDb.annotationDao(),
            agendaViewDao = sourceDb.agendaViewDao(),
            chatConversationDao = sourceDb.chatConversationDao(),
            chatMessageDao = sourceDb.chatMessageDao(),
            snapshot = FakeReadSnapshot(),
            codec = JvmBackupCodec(),
            clock = Clock.System,
            fs = fs,
            cursors = BackupCursorStore(fs = fs, dir = File(tempDir, "cursor").absolutePath),
            backupDir = tempDir.absolutePath,
        )

    /** The importer, writing into the account's database. */
    private fun importer(importerFs: FileSystem = fs) =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-keep-attachment"),
            taskDao = targetDb.taskDao(),
            noteDao = targetDb.noteDao(),
            projectDao = targetDb.projectDao(),
            tagDao = targetDb.tagDao(),
            reminderDao = targetDb.reminderDao(),
            projectReminderDao = targetDb.projectReminderDao(),
            checklistDao = targetDb.checklistDao(),
            tagGroupDao = targetDb.tagGroupDao(),
            projectTagGroupDao = targetDb.projectInheritedTagGroupDao(),
            savedSearchDao = targetDb.savedSearchDao(),
            timeEntryDao = targetDb.timeEntryDao(),
            profileDao = targetDb.profileDao(),
            agendaViewDao = targetDb.agendaViewDao(),
            attachmentDao = targetDb.attachmentDao(),
            annotationDao = targetDb.annotationDao(),
            chatConversationDao = targetDb.chatConversationDao(),
            chatMessageDao = targetDb.chatMessageDao(),
            attachmentStorage = AttachmentStorage(importerFs, attachmentDir),
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = FakeTasksSettingsRepository(),
            unitOfWork = FakeUnitOfWork(),
        )

    /**
     * A disk whose copies fail.
     *
     * The copies a restore takes of the files it writes over live under the
     * `.restore` directory of the attachment storage, and the writes of the
     * attachment files themselves do not. So this disk refuses exactly the
     * copies: a restore that has to take a copy fails, and a restore that has
     * none to take is not touched by it.
     */
    private fun failingRestoreCopies(): FileSystem =
        object : FileSystem by fs {
            override fun openWrite(path: String): ByteSink {
                val sink = fs.openWrite(path)
                if (!path.contains(".restore")) return sink
                return object : ByteSink {
                    override fun write(
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Unit = throw IOException("the disk gave up on " + path)

                    override fun close() = sink.close()
                }
            }
        }
}
