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
 * A parent link, when the chain takes the parent out.
 *
 * ## What these tests are about
 *
 * A parent link is resolved against the tasks the restore leaves behind. The
 * chain is a chain: the base and the changes that follow it, and a removal in a
 * change takes out a task the base wrote. The tasks table carries no foreign
 * key and no cascade, so a child that keeps a link to a task the chain took out
 * points at a task that is not there — and a dangling parent id hides the child
 * from every list that asks for top-level tasks.
 *
 * So the set of tasks the links are resolved against is the state of the whole
 * chain, not the state of one payload: the base's children are written before
 * the change behind them is seen.
 */
@Tag("slow")
@Tag("slow:data")
class BackupRemovalParentLinkTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("remove-parent-owner")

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
     * The base carries the parent and the child; the change behind it takes the
     * parent out.
     *
     * The parent is not there any more, so the child must not keep a link to
     * it: the child comes back as a task of its own.
     */
    @Test
    fun `a child of a task the chain takes out does not keep the parent link`() =
        runTest {
            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                parent("task-parent"),
                                child("task-child", "task-parent"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        removal("task-parent"),
                    ),
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.none { it.id == "task-parent" },
                "the chain takes the parent out, so the parent is not there",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels: the chain does not take it out")
            assertEquals(
                null,
                childRow.parentTaskId,
                "a child must not keep a link to a task the chain took out",
            )
        }

    /**
     * The chain takes the parent out and writes it again further down.
     *
     * The parent is there at the end, so the child keeps its link: the chain is
     * folded in the order it is applied, and a task that is written again after
     * a removal is there.
     */
    @Test
    fun `a child of a task the chain takes out and writes again keeps the parent link`() =
        runTest {
            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                parent("task-parent"),
                                child("task-child", "task-parent"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        removal("task-parent"),
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(parent("task-parent")),
                        ),
                    ),
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.any { it.id == "task-parent" },
                "the chain writes the parent again, so the parent is there at the end",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels: the chain does not take it out")
            assertEquals(
                "task-parent",
                childRow.parentTaskId,
                "the parent is there at the end, so the child keeps its link",
            )
        }

    /**
     * A restore that keeps the rows the account holds takes nothing out.
     *
     * The removals are dropped whole there, so the parent stays and the child
     * keeps its link.
     */
    @Test
    fun `a restore that keeps the rows the account holds keeps the parent link`() =
        runTest {
            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                parent("task-parent"),
                                child("task-child", "task-parent"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        removal("task-parent"),
                    ),
                keepExistingRows = true,
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.any { it.id == "task-parent" },
                "a restore that keeps the rows the account holds takes nothing out",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels")
            assertEquals(
                "task-parent",
                childRow.parentTaskId,
                "the parent is still there, so the child keeps its link",
            )
        }

    /**
     * A child the account already holds loses its link to a task that is gone.
     *
     * The child is the account's own row: the restore did not write it. But the
     * restore is what took its parent away, and the tasks table carries no
     * foreign key and no cascade — so the link is taken away with the parent.
     */
    @Test
    fun `a child the account already holds loses its link to a task the chain takes out`() =
        runTest {
            // The account holds the parent and its child.
            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                parent("task-parent"),
                                child("task-child", "task-parent"),
                            ),
                    ),
                    "seed.zip",
                ),
            )

            // The chain says the parent is gone.
            restore(
                writeArchive(
                    BackupPayload(schemaVersion = BackupFormat.json_schema_version),
                    "base.zip",
                ),
                changes =
                    listOf(
                        removal("task-parent"),
                    ),
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.none { it.id == "task-parent" },
                "the chain takes the parent out, so the parent is not there",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child is the account's own row: it is still there")
            assertEquals(
                null,
                childRow.parentTaskId,
                "a child must not keep a link to a task that is not there, not even a child the " +
                    "restore did not write",
            )
        }

    /**
     * A child keeps its link when the chain writes the parent again.
     *
     * The parent is there at the end, so the link is not taken away: the set of
     * the tasks that are there is the same one the parent links are resolved
     * against.
     */
    @Test
    fun `a child the account already holds keeps its link when the chain writes the parent again`() =
        runTest {
            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                parent("task-parent"),
                                child("task-child", "task-parent"),
                            ),
                    ),
                    "seed.zip",
                ),
            )

            restore(
                writeArchive(
                    BackupPayload(schemaVersion = BackupFormat.json_schema_version),
                    "base.zip",
                ),
                changes =
                    listOf(
                        removal("task-parent"),
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(parent("task-parent")),
                        ),
                    ),
            )

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.any { it.id == "task-parent" },
                "the chain writes the parent again, so the parent is there at the end",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child is the account's own row: it is still there")
            assertEquals(
                "task-parent",
                childRow.parentTaskId,
                "the parent is there at the end, so the link stays",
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
        assertTrue(written.isSuccess, "the archive was not written: ${written.exceptionOrNull()}")
        return path
    }

    /** A change that says the task with [id] is gone. */
    private fun removal(id: String): BackupPayload =
        BackupPayload(
            schemaVersion = BackupFormat.json_schema_version,
            removals = mapOf(BackupEntityKind.TASKS to listOf(id)),
        )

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

    /** The restore under test: the archive at [path] and the changes behind it. */
    private suspend fun restore(
        path: String,
        changes: List<BackupPayload> = emptyList(),
        keepExistingRows: Boolean = false,
    ): RestoreResult {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    entries = changes.map { change(it) },
                    keepExistingRows = keepExistingRows,
                ),
            )
        assertTrue(restored.isSuccess, "the restore failed: ${restored.exceptionOrNull()}")
        return restored.getOrThrow()
    }

    /** One change of the chain, as the bytes the importer reads. */
    private fun change(payload: BackupPayload): ByteArray {
        val delta =
            BackupDelta(
                schemaVersion = BackupFormat.json_schema_version,
                cursor = now,
                payload = payload,
            )
        return StableJson.encodeToString(BackupDelta.serializer(), delta).encodeToByteArray()
    }

    /** The importer under test. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-remove-parent"),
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
