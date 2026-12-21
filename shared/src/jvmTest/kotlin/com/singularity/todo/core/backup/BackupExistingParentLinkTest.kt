package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * A parent link, when the parent is the account's own row.
 *
 * ## What these tests are about
 *
 * The set of tasks a parent link is resolved against is the set of tasks that
 * are there when the restore has run — not the set the archive happens to
 * carry. A restore is additive everywhere but the removals, so a task the
 * account already holds is there afterwards, and a child the archive brings
 * with it may name that task as its parent.
 *
 * The archive does not have to repeat the parent: the account holds it, and a
 * child whose parent is right there must not be pushed to the top level
 * because the archive did not mention the parent.
 */
@Tag("slow")
@Tag("slow:data")
class BackupExistingParentLinkTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("existing-parent-owner")

    private val fs = JvmFileSystem()
    private val settings = FakeTasksSettingsRepository()
    private val attachmentStorage by lazy {
        AttachmentStorage(
            fs,
            File(fixture.directory(), "attachments").absolutePath,
        )
    }
    private val now = Clock.System.now().toEpochMilliseconds()

    @BeforeEach
    fun setUp() {
        db = fixture.database()
    }

    /**
     * The account holds the parent; the archive brings only the child.
     *
     * The restore keeps the rows the account holds, so the parent stays, and
     * the child the archive brings points at it: the link is kept.
     */
    @Test
    fun `a child of a task the account already holds keeps the parent link`() =
        runTest {
            seedAccount()

            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(child("task-child", "task-parent")),
                    ),
                    "base.zip",
                ),
                keepExistingRows = true,
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.any { it.id == "task-parent" },
                "a restore that keeps the rows the account holds leaves the parent there",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels: the account does not hold it")
            assertEquals(
                "task-parent",
                childRow.parentTaskId,
                "the parent is there, so the child keeps its link even though the archive " +
                    "does not carry the parent",
            )
        }

    /**
     * The same, without keeping the rows the account holds.
     *
     * A restore is additive everywhere but the removals, so the parent the
     * account holds is there afterwards either way — and the link is kept.
     */
    @Test
    fun `a child of a task the account already holds keeps the parent link in an additive restore`() =
        runTest {
            seedAccount()

            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(child("task-child", "task-parent")),
                    ),
                    "base.zip",
                ),
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.any { it.id == "task-parent" },
                "an additive restore leaves the rows the account holds alone",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels")
            assertEquals(
                "task-parent",
                childRow.parentTaskId,
                "the parent is there, so the child keeps its link",
            )
        }

    // ── the account ───────────────────────────────────────────────────────────

    /** The account holds a task of its own: the parent of the child the archive brings. */
    private suspend fun seedAccount() {
        restore(
            writeArchive(
                BackupPayload(
                    schemaVersion = BackupFormat.json_schema_version,
                    tasks = listOf(parent("task-parent")),
                ),
                "seed.zip",
            ),
        )
    }

    // ── the archive ───────────────────────────────────────────────────────────

    /** The archive that carries [payload], written at [name], and its path. */
    private suspend fun writeArchive(
        payload: BackupPayload,
        name: String,
    ): String {
        val payloadBytes =
            StableJson
                .encodeToString(BackupPayload.serializer(), payload)
                .encodeToByteArray()
        val manifest =
            BackupDomain.buildManifest(
                appVersion = "test",
                nowEpochMillis = now,
                userId = owner,
                payloadBytes = payloadBytes,
                counts = BackupDomain.countsOf(payload),
                payloadEncoding = BackupPayloadEncoding.JSON,
            )
        val manifestBytes =
            StableJson
                .encodeToString(BackupManifest.serializer(), manifest)
                .encodeToByteArray()
        val path = File(fixture.directory(), name).absolutePath
        val written =
            JvmBackupCodec().export(
                manifestBytes,
                payloadBytes,
                BackupFormat.ENTRY_JSON_PAYLOAD,
                emptyList(),
                path,
                fs,
            )
        assertTrue(written.isSuccess, "the archive was not written")
        return path
    }

    /** A task row of the archive that stands on its own. */
    private fun parent(id: String) =
        TaskDto(
            id = id,
            title = "a parent",
            createdAt = now,
            updatedAt = now,
        )

    /** A task row of the archive that is a child of [parentTaskId]. */
    private fun child(
        id: String,
        parentTaskId: String,
    ) = TaskDto(
        id = id,
        title = "a child",
        parentTaskId = parentTaskId,
        createdAt = now,
        updatedAt = now,
    )

    // ── the restore ───────────────────────────────────────────────────────────

    /** The restore under test: the archive at [path]. */
    private suspend fun restore(
        path: String,
        keepExistingRows: Boolean = false,
    ): RestoreResult {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    keepExistingRows = keepExistingRows,
                ),
            )
        assertTrue(restored.isSuccess, "the restore failed")
        return restored.getOrThrow()
    }

    /** The importer under test. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-existing-parent"),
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
            agendaViewDao = db.agendaViewDao(),
            attachmentDao = db.attachmentDao(),
            annotationDao = db.annotationDao(),
            chatConversationDao = db.chatConversationDao(),
            chatMessageDao = db.chatMessageDao(),
            attachmentStorage = attachmentStorage,
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = RoomUnitOfWork(db),
        )
}
