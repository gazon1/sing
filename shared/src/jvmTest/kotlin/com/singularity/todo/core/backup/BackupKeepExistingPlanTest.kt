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
 * A restore that keeps the rows the account has, when the chain decides late.
 *
 * ## What these tests are about
 *
 * The restore is a chain: a base and the changes that follow it. The exclusion
 * of a task that belongs to a series the account holds has to be known before
 * the first link is written — a link in the base that names a task the change
 * behind it leaves out is written before the change has been seen, and nothing
 * takes it back.
 *
 * So the plan is computed over the whole chain, before anything is written, and
 * every payload of the chain obeys it.
 *
 * The links are read with raw SQL on purpose. The DAO reads the links through
 * the tasks of the user, so an orphan link — a link to a task that was not
 * written — is invisible to it, which is exactly the row these tests are about.
 */
@Tag("slow")
@Tag("slow:data")
class BackupKeepExistingPlanTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("keep-plan-owner")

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
     * The base carries a link; the change behind it brings the task the link
     * names.
     *
     * The task belongs to a series the account holds, so the task is left out
     * — and the link the base carries for it is a link to a task that is not
     * there. The link tables carry no foreign key, so nothing stops the link
     * from being written: the link has to be filtered by the plan of the whole
     * chain, not by the payload that happens to carry it.
     */
    @Test
    fun `a link the base carries for a task the change leaves out is not written`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tags =
                            listOf(
                                TagDto(
                                    id = "tag-x",
                                    name = "A tag",
                                    color = 0,
                                    createdAt = now,
                                    updatedAt = now,
                                ),
                            ),
                        taskTags =
                            listOf(
                                TaskTagDto(taskId = "task-s2", tagId = "tag-x"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s2", "the archive's other member", "series-1")),
                        ),
                    ),
            )

            assertEquals(
                emptyList(),
                rawTaskTagRows(),
                "the link of a task the chain leaves out must not be written, " +
                    "not even when the payload that carries it comes first",
            )
        }

    /**
     * The base carries the task; the change behind it moves it into a series
     * the account holds.
     *
     * The task is one task, and the chain says where it belongs: the series is
     * held, so the task stays out — in the base and in the change behind it.
     * A task that is restored without its series says one thing about the work
     * and the series says another.
     */
    @Test
    fun `a task the chain leaves out is not restored by the base that carried it`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-s2", "the archive's other member", null)),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s2", "the archive's other member", "series-1")),
                        ),
                    ),
            )

            assertTrue(
                db.taskDao().listAllForUser(owner.value).none { it.id == "task-s2" },
                "the chain leaves the task out, so the base must not restore it either",
            )
        }

    /**
     * The base carries the edges; the change behind it brings the task the
     * edges name.
     *
     * Both ends of an edge are checked: an edge that names a task the chain
     * leaves out names a task that is not there, whichever end it is.
     */
    @Test
    fun `an edge the base carries for a task the change leaves out is not written`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-c", "a task of its own", null)),
                        taskDependencies =
                            listOf(
                                TaskDependencyDto(taskId = "task-s2", dependsOnTaskId = "task-c"),
                                TaskDependencyDto(taskId = "task-c", dependsOnTaskId = "task-s2"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s2", "the archive's other member", "series-1")),
                        ),
                    ),
            )

            assertEquals(
                emptyList(),
                rawDependencyRows(),
                "an edge that names a task the chain leaves out must not be written, whichever end it is",
            )
        }

    /**
     * The link of a task that travels is written.
     *
     * The plan is not a blanket: the link of a task the chain keeps travels
     * with it, and only the rows that name a task the chain leaves out stay
     * behind.
     */
    @Test
    fun `the link of a task the chain keeps is written`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-c", "a task of its own", null)),
                        tags =
                            listOf(
                                TagDto(
                                    id = "tag-x",
                                    name = "A tag",
                                    color = 0,
                                    createdAt = now,
                                    updatedAt = now,
                                ),
                            ),
                        taskTags =
                            listOf(
                                TaskTagDto(taskId = "task-c", tagId = "tag-x"),
                            ),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s2", "the archive's other member", "series-1")),
                        ),
                    ),
            )

            assertEquals(
                listOf("task-c:tag-x"),
                rawTaskTagRows(),
                "the link of a task the chain keeps travels with it",
            )
        }

    /**
     * A child that travels does not keep a link to a task that does not.
     *
     * The parent belongs to a series the account holds, so the chain leaves it
     * out. The child stands on its own, so it travels — and it must not keep a
     * link to a task the restore did not write: a dangling parent id hides
     * the child from every list that asks for top-level tasks.
     */
    @Test
    fun `a child of a task the chain leaves out does not keep the parent link`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                member("task-s2", "the archive's other member", "series-1"),
                                child("task-child", "a child of its own", "task-s2"),
                            ),
                    ),
                    "base.zip",
                )

            restore(base)

            val rows = db.taskDao().listAllForUser(owner.value)
            assertTrue(
                rows.none { it.id == "task-s2" },
                "the chain leaves the parent out, so the parent is not written",
            )
            val childRow = rows.firstOrNull { it.id == "task-child" }
            assertNotNull(childRow, "the child travels: it stands on its own")
            assertEquals(
                null,
                childRow.parentTaskId,
                "a child must not keep a link to a task the restore did not write",
            )
        }

    // ── the account ───────────────────────────────────────────────────────────

    /** The account, holding one member of the series the archive talks about. */
    private suspend fun seedAccount() {
        val path =
            writeArchive(
                BackupPayload(
                    schemaVersion = BackupFormat.json_schema_version,
                    tasks = listOf(member("task-s1", "the account's member", "series-1")),
                ),
                "seed.zip",
            )
        val restored = importer().import(ImportOptions(sourcePath = path, targetUserId = owner))
        assertTrue(restored.isSuccess, "the seed restore failed: ${restored.exceptionOrNull()}")
    }

    /** A task row of the archive, a member of a series or a task of its own. */
    private fun member(
        id: String,
        title: String,
        seriesId: String?,
    ) = TaskDto(
        id = id,
        title = title,
        seriesId = seriesId,
        recurrenceRule = if (seriesId == null) null else "FREQ=WEEKLY",
        createdAt = now,
        updatedAt = now,
    )

    /**
     * A task row of the archive that is a child of [parentTaskId].
     *
     * The child stands on its own as far as a series is concerned — it names no
     * series — so it travels even when its parent does not.
     */
    private fun child(
        id: String,
        title: String,
        parentTaskId: String,
    ) = TaskDto(
        id = id,
        title = title,
        parentTaskId = parentTaskId,
        createdAt = now,
        updatedAt = now,
    )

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

    // ── the restore ───────────────────────────────────────────────────────────

    /** The restore under test: the archive at [path] and the changes behind it. */
    private suspend fun restore(
        path: String,
        changes: List<BackupPayload> = emptyList(),
    ): RestoreResult {
        val restored =
            importer().import(
                ImportOptions(
                    sourcePath = path,
                    targetUserId = owner,
                    entries = changes.map { change(it) },
                    keepExistingRows = true,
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
            log = Logger(loggerConfigInit(CommonWriter()), "backup-keep-plan"),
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

    // ── what the tables really hold ───────────────────────────────────────────

    /**
     * The rows of the task-tag table, as the table holds them.
     *
     * The DAO reads the links through the tasks of the user, so an orphan link
     * is invisible to it. This reads the table itself.
     */
    private suspend fun rawTaskTagRows(): List<String> =
        db.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared(
                "SELECT task_id || ':' || tag_id FROM task_tags ORDER BY task_id, tag_id",
            ) { statement ->
                buildList {
                    while (statement.step()) {
                        add(statement.getText(0))
                    }
                }
            }
        }

    /** The rows of the dependency table, as the table holds them. */
    private suspend fun rawDependencyRows(): List<String> =
        db.useConnection(isReadOnly = true) { transactor ->
            transactor.usePrepared(
                "SELECT task_id || ':' || depends_on_task_id FROM task_dependencies ORDER BY 1",
            ) { statement ->
                buildList {
                    while (statement.step()) {
                        add(statement.getText(0))
                    }
                }
            }
        }
}
