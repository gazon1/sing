package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every kind of row comes back from the archive that carries it.
 *
 * ## What is at stake
 *
 * The archive carries twenty kinds of row, and a restore that loses one of them
 * is a restore that succeeds and does not deliver: the person gets their tasks
 * and their notes and no project, and nothing says that the project was left
 * behind.
 *
 * So the restore is checked over every kind at once, and the check is a restore
 * and not a helper: the archive is written, read back and applied, and the
 * rows of every kind are counted afterwards.
 *
 * ## The three things that are easy to lose
 *
 * - a **row of a kind nobody looked at** — the archive carries it, the restore
 *   does not write it;
 * - a **row the archive says is gone** — it travels in the payload and is taken
 *   out again, and it must not be there afterwards;
 * - the **file of an attachment** — the row comes back and the bytes do not, and
 *   the row then points at a file that is not there.
 */
@Tag("fast")
class BackupEveryKindRestoreTest {
    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-every-kind-").toFile() }
    private val tempDir: File by tempDirLazy

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    private val fs = JvmFileSystem()
    private val targetDb = FakeAppDatabase()
    private val owner = UserId("every-kind-owner")
    private val settings = FakeTasksSettingsRepository()

    /**
     * A row of every kind comes back.
     */
    @Test
    fun `a row of every kind comes back`() =
        runTest {
            val path = writeArchive("every-kind.zip", payloadOfEveryKind())

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertEquals(
                listOf("task-1", "task-2"),
                targetDb
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
            )
            assertEquals(listOf("note-1"), targetDb.noteDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("project-1"), targetDb.projectDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("tag-1"), targetDb.tagDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("group-1"), targetDb.tagGroupDao().listAllForUser(owner.value).map { it.id })
            assertEquals(
                listOf("task-1" to "tag-1"),
                targetDb.taskDao().listAllTagsForUser(owner.value).map { it.taskId to it.tagId },
            )
            assertEquals(
                listOf("task-1" to "task-2"),
                targetDb.taskDao().listAllDependenciesForUser(owner.value).map { it.taskId to it.dependsOnTaskId },
            )
            assertEquals(
                listOf("project-1" to "group-1"),
                targetDb
                    .projectInheritedTagGroupDao()
                    .listAllForUser(
                        owner.value,
                    ).map { it.projectId to it.tagGroupId },
            )
            assertEquals(listOf("reminder-1"), targetDb.reminderDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("reminder-2"), targetDb.projectReminderDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("item-1"), targetDb.checklistDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("search-1"), targetDb.savedSearchDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("view-1"), targetDb.agendaViewDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("entry-1"), targetDb.timeEntryDao().listAllForUser(owner.value).map { it.id })
            // The profile comes back with the owner it had in the archive: a
            // profile that belongs to nobody is not claimed by the restore —
            // claiming it is the business of the account that signs in.
            assertEquals(listOf("profile-1"), targetDb.profileDao().listAll().map { it.id })
            assertEquals(listOf("attachment-1"), targetDb.attachmentDao().listAllForUser(owner.value).map { it.id })
            assertEquals(listOf("annotation-1"), targetDb.annotationDao().listAllForUser(owner.value).map { it.id })
            assertEquals(
                listOf("conversation-1"),
                targetDb.chatConversationDao().listAllForUser(owner.value).map { it.id },
            )
            assertEquals(listOf("message-1"), targetDb.chatMessageDao().listAllForUser(owner.value).map { it.id })
        }

    /**
     * A row the archive says is gone does not come back.
     *
     * The removals travel with the payload, and a row that is carried and taken
     * out is not there afterwards — the restore writes what the archive carries
     * and then applies what the archive says is not there any more.
     */
    @Test
    fun `a row the archive says is gone does not come back`() =
        runTest {
            val payload =
                payloadOfEveryKind().copy(
                    removals = mapOf(BackupEntityKind.NOTES to listOf("note-1")),
                )
            val path = writeArchive("with-removal.zip", payload)

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            assertTrue(
                targetDb.noteDao().listAllForUser(owner.value).isEmpty(),
                "the note the archive says is gone came back anyway",
            )
            assertEquals(
                listOf("task-1", "task-2"),
                targetDb
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
                "the rows the archive does carry are still there",
            )
        }

    /**
     * The file of an attachment is written, and it is the file the archive carried.
     *
     * The row of an attachment is a promise about a file: the row says how many
     * bytes the file has and what they hash to. A restore that brings the row
     * and not the file leaves the person with an attachment that cannot be
     * opened, and the archive claimed otherwise.
     */
    @Test
    fun `the file of an attachment is written and is the file the archive carried`() =
        runTest {
            val bytes = "the bytes of the attachment".encodeToByteArray()
            val file = File(tempDir, "attachment-1.dat")
            file.writeBytes(bytes)

            val payload =
                payloadOfEveryKind().copy(
                    attachments =
                        listOf(
                            AttachmentDto(
                                id = "attachment-1",
                                taskId = "task-1",
                                type = "Image",
                                localPath = file.absolutePath,
                                fileSizeBytes = bytes.size.toLong(),
                                checksum = BackupDomain.sha256Hex(bytes),
                                createdAt = 1L,
                                updatedAt = 1L,
                            ),
                        ),
                )
            val path = writeArchive("with-file.zip", payload, listOf("attachment-1.dat" to file.absolutePath))

            val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
            assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")

            val attachment = targetDb.attachmentDao().listAllForUser(owner.value).single()
            val restoredFile = File(attachment.localPath!!)
            assertTrue(restoredFile.isFile, "the file of the attachment is not there: ${attachment.localPath}")
            assertTrue(
                restoredFile.readBytes().contentEquals(bytes),
                "the file that was written is not the file the archive carried",
            )
        }

    // ─── the fixture ────────────────────────────────────────────────────────────

    /**
     * The payload with a row of every kind, and a second task so that the
     * dependency the fixture carries has both of its ends.
     */
    private fun payloadOfEveryKind(): BackupPayload {
        val base = payloadWithOneRowOfEveryKind()
        return base.copy(
            tasks =
                base.tasks +
                    TaskDto(
                        id = "task-2",
                        title = "Another task",
                        createdAt = base.tasks.first().createdAt,
                        updatedAt = base.tasks.first().updatedAt,
                    ),
        )
    }

    /**
     * The archive of [payload], with a manifest that counts it honestly.
     *
     * The manifest is built the way the export builds it: the counts are the
     * counts of the payload, and the checksum is the checksum of the bytes that
     * are written. An archive whose manifest lies about either is refused
     * before it is read — and the case under test is the restore, not the
     * refusal.
     */
    private suspend fun writeArchive(
        name: String,
        payload: BackupPayload,
        attachments: List<Pair<String, String>> = emptyList(),
    ): String {
        val payloadBytes = BackupPayloadProtobuf.encode(payload)
        val manifest =
            StableJson
                .encodeToString(
                    BackupManifest.serializer(),
                    BackupDomain.buildManifest(
                        appVersion = "test",
                        nowEpochMillis = 1L,
                        userId = owner,
                        payloadBytes = payloadBytes,
                        counts = BackupDomain.countsOf(payload),
                        payloadEncoding = BackupPayloadEncoding.PROTOBUF,
                    ),
                ).encodeToByteArray()
        val path = File(tempDir, name).absolutePath
        JvmBackupCodec()
            .export(
                manifest,
                payloadBytes,
                BackupFormat.ENTRY_PROTOBUF_PAYLOAD,
                attachments,
                path,
                fs,
            ).getOrThrow()
        return path
    }

    /** The importer, writing into the empty target database. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-every-kind"),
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
            attachmentStorage = AttachmentStorage(fs, File(tempDir, "attachments").absolutePath),
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = FakeUnitOfWork(),
        )
}
