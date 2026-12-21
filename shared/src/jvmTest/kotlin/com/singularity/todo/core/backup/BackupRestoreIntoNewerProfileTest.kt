package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TaskEntity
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
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The restore that lands on a profile that has moved on.
 *
 * ## What these tests are about
 *
 * The other timestamp test asks what moment a restored row carries. This one
 * asks the harder question: what happens when the archive is *older* than the
 * profile it lands in — the ordinary case for a backup that was taken a while
 * ago and is restored into a phone that has moved on since.
 *
 * Three things have to hold, and each of them can break without the others
 * noticing:
 *
 * - the rows the account already holds keep their own moments (a restore that
 *   wrote the moment of the restore over them would make a profile that had
 *   moved on look as if it had just been touched);
 * - the rows the account does not have come back with the moments the archive
 *   carried;
 * - the change that follows the restore does not count the restored rows as
 *   changes — the delta's fingerprint is taken over the row's own content, the
 *   moment among it, so a restore that kept the moments leaves rows that are
 *   the rows the last export wrote.
 *
 * See `docs/decisions/2026-12-09-a-restored-row-keeps-its-source-timestamps.md`.
 */
@Tag("fast")
class BackupRestoreIntoNewerProfileTest {
    private val tempDirLazy = lazy { Files.createTempDirectory("singularity-backup-newer-").toFile() }
    private val tempDir: File by tempDirLazy

    private val backupDir: String get() = File(tempDir, "backups").absolutePath

    private val fs = JvmFileSystem()

    private val sourceDb = FakeAppDatabase()

    private val targetDb = FakeAppDatabase()

    private val owner = UserId("newer-profile-user")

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
     * A restore into a profile that already has newer rows.
     *
     * The archive is older than the account it lands in. The rows the account
     * already holds keep their own moments, and the rows the account does not
     * have come back with the moments the archive carried.
     */
    @Test
    fun `a restore into a profile with newer rows leaves the newer rows' moments alone`() =
        runTest {
            seedTask("t-1", "the archive's task", sourceMoment)
            seedTask("t-2", "only in the archive", sourceMoment)
            export("a.zip")
            // The account already holds the task, and it is newer than the archive.
            targetDb.taskDao().upsert(task("t-1", "the account's own task", laterMoment))

            restore("$backupDir/a.zip", keepExisting = true)

            val kept = targetDb.taskDao().listAllForUser(owner.value).first { it.id == "t-1" }
            assertEquals(
                laterMoment,
                kept.updatedAt,
                "a row the account already holds keeps the moment it had",
            )
            assertEquals(
                "the account's own task",
                kept.title,
                "a row the account already holds keeps the account's own version",
            )
            val written = targetDb.taskDao().listAllForUser(owner.value).first { it.id == "t-2" }
            assertEquals(
                sourceMoment,
                written.updatedAt,
                "a row the account does not have comes back with the moment the archive carried",
            )
        }

    /**
     * A tag whose name the account already holds keeps the archive's moments.
     *
     * The account's index says two tags of one profile cannot carry one name,
     * so the archive's tag takes a numbered name. The rename is the importer's
     * work and not a change of the row: the row keeps its id, its links and the
     * moments the archive carried.
     */
    @Test
    fun `a tag whose name the account already holds keeps the moments the archive carried`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            seedTag()
            export("a.zip")
            targetDb.tagDao().upsert(
                TagEntity(
                    id = "tag-own",
                    userId = owner.value,
                    name = "A tag",
                    nameNormalized = "a tag",
                    color = 0xFF2196F3.toInt(),
                    createdAt = laterMoment,
                    updatedAt = laterMoment,
                    groupId = null,
                    sortOrder = 0,
                    deletedAt = null,
                ),
            )

            restore("$backupDir/a.zip")

            val renamed = targetDb.tagDao().listAllForUser(owner.value).first { it.id == "tag-1" }
            assertEquals("A tag (2)", renamed.name, "the archive's tag takes a numbered name")
            assertEquals(
                sourceMoment,
                renamed.createdAt,
                "the renamed tag keeps the moment the archive carried",
            )
            assertEquals(
                sourceMoment,
                renamed.updatedAt,
                "the renamed tag keeps the moment the archive carried",
            )
            val own = targetDb.tagDao().listAllForUser(owner.value).first { it.id == "tag-own" }
            assertEquals(laterMoment, own.updatedAt, "the account's own tag is left alone")
        }

    /**
     * A change written after the restore does not count the restored rows as changes.
     *
     * The change that follows a snapshot is written from the rows the last
     * export wrote, compared row by row. The comparison is a fingerprint over
     * the row's own content — the moment among it — so a restore that kept the
     * archive's moments leaves rows that are the rows the last export wrote,
     * and there is nothing to write.
     *
     * A restore that stamped the moment of the restore over the rows would make
     * every restored row look changed, and the account would carry a change it
     * never made. This is the test that holds that promise executable.
     */
    @Test
    fun `a change after the restore does not count the restored rows as changes`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")

            restore("$backupDir/a.zip")
            export("b.zip", db = targetDb)

            assertFalse(
                fs.exists("$backupDir/b.zip.delta"),
                "the restored rows are the rows the last export wrote, so there is no change to write",
            )
        }

    /**
     * A row that really did change is still carried by the change that follows.
     *
     * The test above says that a restored row is not a change. This one says
     * that the comparison is not blind: a row the account changed after the
     * restore is carried by the next change, as it always was.
     */
    @Test
    fun `a row that changed after the restore is carried by the change that follows`() =
        runTest {
            seedTask("t-1", "before", sourceMoment)
            export("a.zip")
            restore("$backupDir/a.zip")
            val restored = targetDb.taskDao().listAllForUser(owner.value).single()
            targetDb.taskDao().upsert(restored.copy(updatedAt = laterMoment))

            export("b.zip", db = targetDb)

            assertTrue(
                fs.exists("$backupDir/b.zip.delta"),
                "a row that changed is carried by the change that follows the snapshot",
            )
        }

    // ── the fixture ───────────────────────────────────────────────────────────

    /** A task row, with the moment it was last changed. */
    private fun task(
        id: String,
        title: String,
        updatedAt: Long,
    ): TaskEntity =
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
        )

    /** Writes a task into the source database. */
    private suspend fun seedTask(
        id: String,
        title: String,
        updatedAt: Long,
    ) {
        sourceDb.taskDao().upsert(task(id, title, updatedAt))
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

    /** Exports the given database into the backup directory. */
    private suspend fun export(
        name: String,
        db: FakeAppDatabase = sourceDb,
    ) {
        val result =
            exporter(db).export(
                ExportOptions(userId = owner, destPath = "$backupDir/$name"),
            )
        assertTrue(result.isSuccess, "the export must succeed: ${result.exceptionOrNull()}")
    }

    /** Restores the archive at [path]. */
    private suspend fun restore(
        path: String,
        keepExisting: Boolean = false,
    ) {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    keepExistingRows = keepExisting,
                ),
            )
        assertTrue(restored.isSuccess, "the restore must succeed: ${restored.exceptionOrNull()}")
    }

    /** The exporter for the given database, writing into the backup directory. */
    private fun exporter(db: FakeAppDatabase) =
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
            log = Logger.withTag("BackupRestoreIntoNewerProfileTest"),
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
