package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotationEntity
import com.singularity.todo.core.database.AgendaViewEntity
import com.singularity.todo.core.database.ChecklistItemEntity
import com.singularity.todo.core.database.NoteEntity
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.SavedSearchEntity
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskReminderEntity
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.timetracking.data.TimeEntryEntity
import com.singularity.todo.test.fakes.FakeAppDatabase
import com.singularity.todo.test.fakes.FakeReadSnapshot
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The moments of a restored row.
 *
 * ## What these tests are about
 *
 * A restore writes rows into the database, and a row carries the moment the person
 * last changed it. The restore used to write its own moment over that one, so every
 * restored row looked equally fresh: the full-text search, the related-task picker
 * and the notes list all order by `updated_at DESC`, and after a restore that order
 * said nothing.
 *
 * So the contract these tests hold is the one the ADR records: **a restored row keeps
 * the moment the archive carried**, and the restore time is not written over it.
 *
 * ## Why the chain and the repeated restore are here too
 *
 * The importer applies a base and the changes that follow it through one path, so a
 * rule that holds for the base and not for the changes is half a rule. And a restore
 * that can be repeated has to be idempotent — the second restore must not move the
 * moment either.
 *
 * See `docs/decisions/2026-12-09-a-restored-row-keeps-its-source-timestamps.md`.
 */
@Tag("fast")
class BackupRestoreTimestampTest {
    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-timestamps-").toFile() }
    private val tempDir: File by tempDirLazy

    private val backupDir: String get() = File(tempDir, "backups").absolutePath

    private val fs = JvmFileSystem()

    private val sourceDb = FakeAppDatabase()

    private val targetDb = FakeAppDatabase()

    private val owner = UserId("timestamp-user")

    private val cursors = BackupCursorStore(fs = fs, dir = File(tempDir, "cursor").absolutePath)

    /** The moment the source row was last changed — old enough to be unmistakable. */
    private val sourceMoment = 1_700_000_000_000L

    /** A later moment: the change that follows the first one. */
    private val laterMoment = 1_700_000_600_000L

    @AfterTest
    fun tearDown() {
        if (tempDirLazy.isInitialized()) tempDir.deleteRecursively()
    }

    /**
     * A restored task keeps the moment the person last changed it.
     *
     * The restore writes the row into another database — a different file, so the
     * claim is "the row came back with its moment" and not "the row was never
     * removed".
     */
    @Test
    fun `a restored task keeps the moment it was last changed`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")

            restore("$backupDir/a.zip")

            val task = targetDb.taskDao().listAllForUser(owner.value).single()
            assertEquals(
                sourceMoment,
                task.updatedAt,
                "the restored task must carry the moment the archive carried, not the moment of the restore",
            )
        }

    /** A restored note keeps its moment too — the rule is the importer's, not a task's. */
    @Test
    fun `a restored note keeps the moment it was last changed`() =
        runTest {
            sourceDb.noteDao().upsert(
                NoteEntity(
                    id = "n-1",
                    userId = owner.value,
                    title = "A note",
                    bodyMarkdown = "Words",
                    bodyHtml = null,
                    isFolder = false,
                    parentNoteId = null,
                    createdAt = sourceMoment,
                    updatedAt = sourceMoment,
                    deletedAt = null,
                    archivedAt = null,
                ),
            )
            export("a.zip")

            restore("$backupDir/a.zip")

            val note = targetDb.noteDao().listAllForUser(owner.value).single()
            assertEquals(
                sourceMoment,
                note.updatedAt,
                "the restored note must carry the moment the archive carried",
            )
        }

    /**
     * The change that follows the base keeps its own moment.
     *
     * A chain is a base and the changes behind it, and both go in through the same
     * path. A change that carried the base's moment would make the chain say that
     * the row was last changed when it was not.
     */
    @Test
    fun `a change in the chain keeps its own moment`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")

            seedTask("t-1", "after", laterMoment)
            export("b.zip")

            restore("$backupDir/a.zip", entries = listOf(fs.readBytes("$backupDir/b.zip.delta")))

            val task = targetDb.taskDao().listAllForUser(owner.value).single()
            assertEquals(
                laterMoment,
                task.updatedAt,
                "the change behind the base carries the later moment, and it is the one that wins",
            )
        }

    /**
     * Restoring the same archive twice leaves the same moment.
     *
     * A restore that can be repeated must be idempotent: the second restore writes
     * the same rows, and the moment they carry is the archive's, not the second
     * restore's.
     */
    @Test
    fun `restoring the same archive twice leaves the same moment`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")

            restore("$backupDir/a.zip")
            restore("$backupDir/a.zip")

            val task = targetDb.taskDao().listAllForUser(owner.value).single()
            assertEquals(
                sourceMoment,
                task.updatedAt,
                "a repeated restore must not move the moment the archive carried",
            )
        }

    /**
     * An archive from the first payload version still restores, with its moments.
     *
     * The old payloads stay readable — that is the promise of the format — and the
     * migration does not touch the timestamps: it fills in the fields the first
     * version did not carry, and the moment is one of the fields it always carried.
     */
    @Test
    fun `an archive from the first payload version restores with the moments it carried`() =
        runTest {
            val payload =
                """{"schemaVersion":1,"tasks":[{"id":"t-1","title":"An old task",""" +
                    """"createdAt":$sourceMoment,"updatedAt":$sourceMoment}]}"""
            val path = writeArchive("old.zip", payload)

            restore(path)

            val task = targetDb.taskDao().listAllForUser(owner.value).single()
            assertEquals(
                sourceMoment,
                task.updatedAt,
                "the migration must not touch the moment the old archive carried",
            )
        }

    /**
     * The restored row is still a local change the sync engine pushes.
     *
     * This is what makes the rule safe: the sync order is the HLC, and the HLC is
     * minted by the push. A restored row carries no clock of its own, so keeping
     * the source's moment says nothing about where the row stands in the sync
     * order — the row is pushed as a change either way.
     */
    @Test
    fun `a restored row is a local change the sync engine pushes`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")

            restore("$backupDir/a.zip")

            val task = targetDb.taskDao().listAllForUser(owner.value).single()
            assertEquals(
                "LOCAL_ONLY",
                task.sync.syncStatus,
                "a restored row is a local change the engine pushes",
            )
            assertNull(task.sync.hlc, "a restored row carries no clock of its own")
        }

    /**
     * The rows around a task keep their moments too.
     *
     * The importer writes more kinds of row than tasks and notes, and each of
     * them has its own writer. A writer that stamped its rows with the moment
     * of the restore would be invisible to the tests that only hold the task:
     * the rule would be half a rule, and the half that was missing is the half
     * the agenda does not show.
     *
     * So the project, the tag, the checklist step, the reminder, the saved
     * search and the time entry are all seeded, restored and read back here.
     */
    @Test
    fun `the rows around a task keep the moments the archive carried`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            seedProject()
            seedTag()
            seedTagGroup()
            seedChecklistItem()
            seedReminder()
            seedSavedSearch()
            seedTimeEntry()
            seedAgendaView()
            export("a.zip")

            restore("$backupDir/a.zip")

            val project = targetDb.projectDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, project.createdAt, "the restored project must carry the moment it was made")
            assertEquals(sourceMoment, project.updatedAt, "the restored project must carry the moment it was changed")

            val tag = targetDb.tagDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, tag.createdAt, "the restored tag must carry the moment it was made")
            assertEquals(sourceMoment, tag.updatedAt, "the restored tag must carry the moment it was changed")

            val step = targetDb.checklistDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, step.createdAt, "the restored checklist step must carry the moment it was made")
            assertEquals(
                sourceMoment,
                step.updatedAt,
                "the restored checklist step must carry the moment it was changed",
            )

            val reminder = targetDb.reminderDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, reminder.createdAt, "the restored reminder must carry the moment it was made")
            assertEquals(sourceMoment, reminder.updatedAt, "the restored reminder must carry the moment it was changed")

            val search = targetDb.savedSearchDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, search.createdAt, "the restored search must carry the moment it was made")
            assertEquals(sourceMoment, search.updatedAt, "the restored search must carry the moment it was changed")

            val entry = targetDb.timeEntryDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, entry.createdAt, "the restored time entry must carry the moment it was made")
            assertEquals(sourceMoment, entry.updatedAt, "the restored time entry must carry the moment it was changed")

            val group = targetDb.tagGroupDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, group.createdAt, "the restored tag group must carry the moment it was made")
            assertEquals(sourceMoment, group.updatedAt, "the restored tag group must carry the moment it was changed")

            val view = targetDb.agendaViewDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, view.createdAt, "the restored agenda view must carry the moment it was made")
            assertEquals(sourceMoment, view.updatedAt, "the restored agenda view must carry the moment it was changed")
        }

    /**
     * The attachment and the note against it keep their moments.
     *
     * The attachment has two ways back: with its bytes, and without them. The
     * row is written either way — a record of what was there, marked by a null
     * path — and the moment is the archive's in both cases.
     */
    @Test
    fun `an attachment and the note against it keep the moments the archive carried`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            seedAttachmentWithBytes()
            seedAttachmentWithoutBytes()
            seedAnnotation()
            export("a.zip")

            restore("$backupDir/a.zip")

            val restored = targetDb.attachmentDao().listAllForUser(owner.value).associateBy { it.id }
            val withBytes = assertNotNull(restored["att-1"])
            assertEquals(sourceMoment, withBytes.createdAt, "the restored attachment must carry the moment it was made")
            assertEquals(
                sourceMoment,
                withBytes.updatedAt,
                "the restored attachment must carry the moment it was changed",
            )
            assertNotNull(withBytes.localPath, "the bytes the archive carried must land on the disk")

            val withoutBytes = assertNotNull(restored["att-2"])
            assertEquals(
                sourceMoment,
                withoutBytes.createdAt,
                "an attachment without bytes keeps the moment it was made",
            )
            assertEquals(
                sourceMoment,
                withoutBytes.updatedAt,
                "an attachment without bytes keeps the moment it was changed",
            )
            assertNull(withoutBytes.localPath, "an attachment without bytes is a record, not a file")

            val annotation = targetDb.annotationDao().listAllForUser(owner.value).single()
            assertEquals(sourceMoment, annotation.createdAt, "the restored note must carry the moment it was made")
            assertEquals(sourceMoment, annotation.updatedAt, "the restored note must carry the moment it was changed")
        }

    // ── the fixture ───────────────────────────────────────────────────────────

    /** Writes a task into the source database. */
    private suspend fun seedTask(
        id: String,
        title: String,
        updatedAt: Long,
    ) {
        sourceDb.taskDao().upsert(
            TaskEntity(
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
                createdAt = updatedAt,
                updatedAt = updatedAt,
                userId = owner.value,
            ),
        )
    }

    /** Exports the source database into the backup directory. */
    private suspend fun export(name: String) {
        val result =
            exporter().export(
                ExportOptions(userId = owner, destPath = "$backupDir/$name"),
            )
        assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
    }

    /** Writes a project into the source database. */
    private suspend fun seedProject() {
        sourceDb.projectDao().upsert(
            ProjectEntity(
                id = "p-1",
                userId = owner.value,
                name = "A project",
                color = 0xFF2196F3.toInt(),
                icon = null,
                description = null,
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                isDefault = false,
                dueDate = null,
                team = null,
                isDeleted = false,
                deletedAt = null,
                closedAt = null,
                parentId = null,
                sortOrder = 0,
                idempotencyKey = null,
                externalId = null,
            ),
        )
    }

    /** Writes a tag into the source database. */
    private suspend fun seedTag() {
        sourceDb.tagDao().upsert(
            TagEntity(
                id = "tag-1",
                userId = owner.value,
                name = "A tag",
                nameNormalized = "a tag",
                color = 0xFF2196F3.toInt(),
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                groupId = null,
                sortOrder = 0,
                deletedAt = null,
            ),
        )
    }

    /** Writes a checklist step into the source database. */
    private suspend fun seedChecklistItem() {
        sourceDb.checklistDao().upsert(
            ChecklistItemEntity(
                id = "c-1",
                taskId = "t-1",
                title = "A step",
                isCompleted = false,
                sortOrder = 0,
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
            ),
        )
    }

    /** Writes a tag group into the source database. */
    private suspend fun seedTagGroup() {
        sourceDb.tagGroupDao().upsert(
            TagGroupEntity(
                id = "tg-1",
                userId = owner.value,
                name = "A group",
                color = 0xFF2196F3.toInt(),
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                deletedAt = null,
            ),
        )
    }

    /** Writes a saved agenda view into the source database. */
    private suspend fun seedAgendaView() {
        sourceDb.agendaViewDao().upsert(
            AgendaViewEntity(
                id = "av-1",
                userId = owner.value,
                name = "A view",
                sectionsJson = "[]",
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
            ),
        )
    }

    /** Writes a reminder into the source database. */
    private suspend fun seedReminder() {
        sourceDb.reminderDao().upsert(
            TaskReminderEntity(
                id = "r-1",
                taskId = "t-1",
                userId = owner.value,
                type = "gentle",
                offsetMinutes = -10,
                fireAt = sourceMoment,
                recurringPattern = null,
                viewId = null,
                lastFiredAt = null,
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
            ),
        )
    }

    /** Writes a saved search into the source database. */
    private suspend fun seedSavedSearch() {
        sourceDb.savedSearchDao().upsert(
            SavedSearchEntity(
                id = "s-1",
                userId = owner.value,
                name = "A search",
                queryString = "milk",
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
            ),
        )
    }

    /** Writes a time entry into the source database. */
    private suspend fun seedTimeEntry() {
        sourceDb.timeEntryDao().upsert(
            TimeEntryEntity(
                id = "te-1",
                taskId = "t-1",
                userId = owner.value,
                startedAt = sourceMoment,
                endedAt = null,
                kind = "manual",
                source = "manual",
                note = null,
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                deletedAt = null,
            ),
        )
    }

    /** Writes an attachment whose bytes are on the disk into the source database. */
    private suspend fun seedAttachmentWithBytes() {
        val bytes = "first line\nsecond line\n".encodeToByteArray()
        val storage = AttachmentStorage(fs, File(tempDir, "source-attachments").absolutePath)
        val path = storage.saveBytes("t-1", "att-1", bytes, "txt").getOrThrow()
        val checksum = storage.computeChecksum(path).getOrThrow()
        sourceDb.attachmentDao().upsert(
            AttachmentEntity(
                id = "att-1",
                taskId = "t-1",
                userId = owner.value,
                type = "file",
                url = null,
                title = "notes.txt",
                localPath = path,
                remoteUrl = null,
                fileSizeBytes = bytes.size.toLong(),
                mimeType = "text/plain",
                checksum = checksum,
                syncStatus = "Pending",
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                deletedAt = null,
                serverVersion = 0L,
                hlc = null,
            ),
        )
    }

    /** Writes an attachment whose bytes are not there into the source database. */
    private suspend fun seedAttachmentWithoutBytes() {
        sourceDb.attachmentDao().upsert(
            AttachmentEntity(
                id = "att-2",
                taskId = "t-1",
                userId = owner.value,
                type = "file",
                url = null,
                title = "missing.txt",
                localPath = null,
                remoteUrl = null,
                fileSizeBytes = 0L,
                mimeType = "text/plain",
                checksum = null,
                syncStatus = "Pending",
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                deletedAt = null,
                serverVersion = 0L,
                hlc = null,
            ),
        )
    }

    /** Writes a note against the attachment into the source database. */
    private suspend fun seedAnnotation() {
        sourceDb.annotationDao().upsert(
            AttachmentAnnotationEntity(
                id = "an-1",
                attachmentId = "att-1",
                userId = owner.value,
                rangeStart = 0,
                rangeEnd = 5,
                quote = "first",
                note = "a note about it",
                syncStatus = "Pending",
                createdAt = sourceMoment,
                updatedAt = sourceMoment,
                deletedAt = null,
                serverVersion = 0L,
                hlc = null,
            ),
        )
    }

    /** Restores the archive at [path], with the changes behind it. */
    private suspend fun restore(
        path: String,
        entries: List<ByteArray> = emptyList(),
        keepExisting: Boolean = false,
    ) {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    entries = entries,
                    keepExistingRows = keepExisting,
                ),
            )
        assertTrue(restored.isSuccess, "the restore must succeed: ${restored.exceptionOrNull()}")
    }

    /** Writes an archive carrying the raw [payload] text, and returns its path. */
    private suspend fun writeArchive(
        name: String,
        payload: String,
    ): String {
        val payloadBytes = payload.encodeToByteArray()
        val manifest =
            BackupDomain
                .buildManifest(
                    appVersion = "test",
                    nowEpochMillis = sourceMoment,
                    userId = owner,
                    payloadBytes = payloadBytes,
                    counts = EntityCounts(tasks = 1),
                    payloadEncoding = BackupPayloadEncoding.JSON,
                ).copy(schemaVersion = rowShapeOf(payload))
        val manifestBytes =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifest)
                .encodeToByteArray()
        val path = File(backupDir, name).absolutePath
        val written =
            JvmBackupCodec().export(
                manifestBytes,
                payloadBytes,
                BackupFormat.ENTRY_JSON_PAYLOAD,
                emptyList(),
                path,
                fs,
            )
        assertTrue(written.isSuccess, "the archive was not written: ${written.exceptionOrNull()}")
        return path
    }

    /**
     * The shape of the rows the payload carries.
     *
     * The manifest says what shape the rows of the archive are, and the
     * payload says the same thing in its own header — and the archives of the
     * day wrote the same number in both places. A fixture that says one thing
     * in the manifest and another in the payload is an archive that does not
     * hold together, and the restore refuses it.
     */
    private fun rowShapeOf(payload: String): Int =
        Regex("\"schemaVersion\":(\\d+)")
            .find(payload)
            ?.groupValues
            ?.get(1)
            ?.toInt()
            ?: BackupFormat.json_schema_version

    /** The exporter, writing into the backup directory. */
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
            cursors = cursors,
            backupDir = backupDir,
        )

    /** The importer, writing into the target database. */
    private fun importer() =
        BackupImporter(
            log = Logger.withTag("BackupRestoreTimestampTest"),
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
            tasksSettings = FakeTasksSettingsRepository(),
            unitOfWork = FakeUnitOfWork(),
        )
}
