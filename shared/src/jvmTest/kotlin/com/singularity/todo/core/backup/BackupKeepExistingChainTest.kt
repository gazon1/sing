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
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * A restore that keeps the rows the account has, when the restore is a chain.
 *
 * ## What these tests are about
 *
 * A restore is not always one payload: an archive may be a base and the changes
 * that follow it. "Keep the rows the account has" has to mean the same thing to
 * every payload of that chain, or the chain restores a state nobody asked for.
 *
 * The failure is about the series. A series is kept as a group: when the account
 * already holds a member of a series, the whole series is left alone — in the
 * base and in every change behind it. The account holds a member even when the
 * payload carries none of them: the member the account has is the whole evidence
 * there is.
 *
 * The links are the second half. A task that is left out of a series leaves its
 * tag links and its dependency edges behind, and the link tables carry no
 * foreign key: a link written for a task that is not there is a link to nothing.
 *
 * The links are read with raw SQL on purpose. The DAO reads the links through
 * the tasks of the user, so an orphan link — a link to a task that was not
 * written — is invisible to it, which is exactly the row these tests are about.
 */
@Tag("slow")
@Tag("slow:data")
class BackupKeepExistingChainTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("keep-chain-owner")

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
     * The base carries the member the account has; the change carries the member
     * the account does not have.
     *
     * The series is held: the account has a member of it. The change must not
     * write the rest of the series into it, or the account ends up holding two
     * versions of one piece of work — one from the account and one from the
     * archive.
     */
    @Test
    fun `a change behind the base does not restore a member of a series the account holds`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-s1", "the account's member", "series-1")),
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
                "the change must not write the rest of a series the account holds",
            )
            assertEquals(
                "the account's member",
                task("task-s1").title,
                "the member the account has keeps the account's version",
            )
        }

    /**
     * The base carries the member the account does not have; the change carries
     * the member the account has.
     *
     * The order of the chain must not decide the answer. The account holds a
     * member of the series, so the series is held, and the member the base
     * carries is left out — even though the change behind it is the payload that
     * mentions the member the account has.
     */
    @Test
    fun `the base of a chain does not restore a member of a series the account holds`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-s2", "the archive's other member", "series-1")),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s1", "the account's member", "series-1")),
                        ),
                    ),
            )

            assertTrue(
                db.taskDao().listAllForUser(owner.value).none { it.id == "task-s2" },
                "the base must not write the rest of a series the account holds",
            )
            assertEquals(
                "the account's member",
                task("task-s1").title,
                "the member the account has keeps the account's version",
            )
        }

    /**
     * A task that is left out of a series takes its tag links with it.
     *
     * The link tables carry no foreign key, so nothing stops the restore from
     * writing a link to a task that is not there. The link travels with the task
     * it belongs to: the link of a task that was left out is not written, and
     * the link of a task that did travel still is.
     */
    @Test
    fun `an excluded member takes its tag links with it`() =
        runTest {
            seedAccount()

            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                member("task-s2", "the archive's other member", "series-1"),
                                member("task-c", "a task of its own", null),
                            ),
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
                                TaskTagDto(taskId = "task-c", tagId = "tag-x"),
                            ),
                    ),
                    "links.zip",
                ),
            )

            assertEquals(
                listOf("task-c:tag-x"),
                rawTaskTagRows(),
                "the link of the task that was left out must not be written, " +
                    "and the link of the task that travelled must be",
            )
        }

    /**
     * A task that is left out of a series takes its dependency edges with it.
     *
     * Both ends of an edge are checked: an edge that names a task the restore
     * left out names a task that is not there, whichever end it is.
     */
    @Test
    fun `an excluded member takes its dependency edges with it`() =
        runTest {
            seedAccount()

            restore(
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks =
                            listOf(
                                member("task-s2", "the archive's other member", "series-1"),
                                member("task-c", "a task of its own", null),
                            ),
                        taskDependencies =
                            listOf(
                                TaskDependencyDto(taskId = "task-s2", dependsOnTaskId = "task-s1"),
                                TaskDependencyDto(taskId = "task-s1", dependsOnTaskId = "task-s2"),
                                TaskDependencyDto(taskId = "task-c", dependsOnTaskId = "task-s1"),
                            ),
                    ),
                    "deps.zip",
                ),
            )

            assertEquals(
                listOf("task-c:task-s1"),
                rawDependencyRows(),
                "an edge that names the task that was left out must not be written, whichever end it is",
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

    /**
     * The change behind the base carries the newer version of a task.
     *
     * The account does not have the task, so the task is the restore's to
     * write — and the chain is applied in order: the base writes the task, and
     * the change behind it writes it again, in the version the change carries.
     * The task the account does not have ends up in the version the change
     * says, which is the state the archive was in when it was made.
     */
    @Test
    fun `a change behind the base carries the newer version of a task`() =
        runTest {
            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-1", "Old", null)),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-1", "New", null)),
                        ),
                    ),
            )

            assertEquals(
                "New",
                task("task-1").title,
                "the task the account does not have must end up in the version the change carries",
            )
        }

    /**
     * The change behind the base carries the newer version of a note.
     *
     * The same rule, for another writer: a note is written with an upsert, so
     * the second write of the note is the update the change carries.
     */
    @Test
    fun `a change behind the base carries the newer version of a note`() =
        runTest {
            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        notes = listOf(note("note-1", "Old note")),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            notes = listOf(note("note-1", "New note")),
                        ),
                    ),
            )

            assertEquals(
                "New note",
                db
                    .noteDao()
                    .listAllForUser(owner.value)
                    .single { it.id == "note-1" }
                    .title,
                "the note the account does not have must end up in the version the change carries",
            )
        }

    /**
     * The account's own task keeps its own version.
     *
     * The rule above is about the rows the account does *not* have. The row it
     * does have is left alone: the restore was asked to keep it, and the
     * change's version of it is not the archive's to put there.
     */
    @Test
    fun `the account's own task keeps its own version`() =
        runTest {
            seedAccount()

            val base =
                writeArchive(
                    BackupPayload(
                        schemaVersion = BackupFormat.json_schema_version,
                        tasks = listOf(member("task-s1", "Old", "series-1")),
                    ),
                    "base.zip",
                )

            restore(
                base,
                changes =
                    listOf(
                        BackupPayload(
                            schemaVersion = BackupFormat.json_schema_version,
                            tasks = listOf(member("task-s1", "New", "series-1")),
                        ),
                    ),
            )

            assertEquals(
                "the account's member",
                task("task-s1").title,
                "the task the account holds must keep the account's version",
            )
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

    /** A note row of the archive. */
    private fun note(
        id: String,
        title: String,
    ) = NoteDto(
        id = id,
        title = title,
        createdAt = now,
        updatedAt = now,
    )

    /** The task, as the account holds it. */
    private suspend fun task(id: String) = db.taskDao().listAllForUser(owner.value).single { it.id == id }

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
            log = Logger(loggerConfigInit(CommonWriter()), "backup-keep-chain"),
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
