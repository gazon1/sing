package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.RoomReadSnapshot
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * A reference to a row the restore does not write.
 *
 * ## What these tests are about
 *
 * A restore used to write the links as the payload carried them, and only the
 * task's parent was resolved: a note whose parent note was not in the archive,
 * a project whose parent project was not in the archive, a task's tag, a
 * dependency edge and a project's inherited tag group were all written as they
 * came. The link tables carry no foreign key, so such a row lands in the
 * database and stays there — a link to nothing, a child of nothing.
 *
 * The rule the importer follows now is one rule, in one place: every reference
 * is resolved against the rows the restore will write. An own pointer to a row
 * that will not exist is cleared; a join row whose other end will not exist is
 * not written.
 *
 * These tests run the whole way round — a real export into a file, a real
 * import out of it — so the claim is about the archive and the restore, not
 * about a helper.
 */
@Tag("slow")
@Tag("slow:data")
class BackupDanglingReferenceTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val sourceDbLazy = lazy { fixture.database("source") }
    private val sourceDb: AppDatabase by sourceDbLazy

    private val targetDbLazy = lazy { fixture.database("target") }
    private val targetDb: AppDatabase by targetDbLazy

    private val settings = FakeTasksSettingsRepository()
    private val owner = UserId("dangling-reference-owner")
    private val fs = JvmFileSystem()
    private val now = Clock.System.now().toEpochMilliseconds()

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    /**
     * A note whose parent note is not in the archive comes back top-level.
     */
    @Test
    fun aNoteWhoseParentIsNotInTheArchiveComesBackTopLevel() =
        runTest {
            seed()
            restore()

            val note =
                assertNotNull(
                    targetDb.noteDao().getByIdForUser("note-orphan", owner.value),
                    "the note travels: the archive does not carry it, the account does not have it",
                )
            assertNull(
                note.parentNoteId,
                "a parent note the restore does not write leaves the note top-level, not pointing at " +
                    "a row nothing writes",
            )
        }

    /**
     * A project whose parent project is not in the archive comes back top-level.
     */
    @Test
    fun aProjectWhoseParentIsNotInTheArchiveComesBackTopLevel() =
        runTest {
            seed()
            restore()

            val project =
                assertNotNull(
                    targetDb.projectDao().getByIdForUser("project-orphan", owner.value),
                    "the project travels: the archive does not carry it, the account does not have it",
                )
            assertNull(
                project.parentId,
                "a parent project the restore does not write leaves the project top-level, not pointing at " +
                    "a row nothing writes",
            )
        }

    /**
     * A join row whose other end is not in the archive is not written.
     *
     * The tag link, the dependency edge and the inherited tag group all name a
     * second row. The tables that hold them carry no foreign key, so a link
     * written for a row that is not there is a link to nothing — and nothing
     * would ever take it back.
     */
    @Test
    fun aJoinRowWhoseOtherEndIsNotInTheArchiveIsNotWritten() =
        runTest {
            seed()
            restore()

            val tagRefs = targetDb.taskDao().observeTagCrossRefs(owner.value).first()
            assertTrue(
                tagRefs.any { it.tagId == "tag-real" },
                "the tag link that resolves is written — the rule is about the link that does not",
            )
            assertTrue(
                tagRefs.none { it.tagId == "tag-absent" },
                "a task's tag link to a row the restore does not write is not written",
            )

            val dependencies = targetDb.taskDao().observeDependencyCrossRefs(owner.value).first()
            assertTrue(
                dependencies.any { it.dependsOnTaskId == "task-real" },
                "the dependency that resolves is written — the rule is about the edge that does not",
            )
            assertTrue(
                dependencies.none { it.dependsOnTaskId == "task-absent" },
                "a dependency edge to a row the restore does not write is not written",
            )

            val inherited = targetDb.projectInheritedTagGroupDao().listAllForUser(owner.value)
            assertTrue(
                inherited.none { it.tagGroupId == "group-absent" },
                "a project's inherited tag group that the restore does not write is not written",
            )
        }

    /**
     * The rest of the payload comes back intact.
     *
     * The rule is about the references that do not resolve; it is not about
     * throwing the archive away. The task the archive carries comes back, with
     * its own title.
     */
    @Test
    fun theRestOfThePayloadComesBackIntact() =
        runTest {
            seed()
            restore()

            val tasks = targetDb.taskDao().listAllForUser(owner.value)
            val task =
                assertNotNull(
                    tasks.firstOrNull { it.id == "task-good" },
                    "the task the archive carries comes back",
                )
            assertEquals(
                "A task that is here",
                task.title,
                "the row that resolves comes back as it was",
            )
        }

    // ── the account the archive is made of ────────────────────────────────────

    /**
     * The source account: one good task, and the references that name rows
     * nobody has.
     */
    private suspend fun seed() {
        sourceDb.taskDao().upsert(
            TaskDto(
                id = "task-good",
                title = "A task that is here",
                createdAt = now,
                updatedAt = now,
            ).toEntity(owner.value),
        )
        sourceDb.noteDao().upsert(
            NoteDto(
                id = "note-orphan",
                title = "A note whose parent is gone",
                parentNoteId = "note-absent",
                createdAt = now,
                updatedAt = now,
            ).toEntity(owner.value),
        )
        sourceDb.projectDao().upsert(
            ProjectDto(
                id = "project-orphan",
                name = "A project whose parent is gone",
                color = 0xFF3366FF.toInt(),
                parentId = "project-absent",
                createdAt = now,
                updatedAt = now,
            ).toEntity(owner.value),
        )
        // The links that resolve, so the export is known to carry link rows at
        // all: the rule that drops a dangling link cannot pass by the export
        // having dropped every link.
        sourceDb.tagDao().upsert(
            TagDto(
                id = "tag-real",
                name = "A tag that is here",
                color = 0xFF22AA33.toInt(),
                createdAt = now,
                updatedAt = now,
            ).toEntity(owner.value),
        )
        sourceDb.taskDao().upsert(
            TaskDto(
                id = "task-real",
                title = "A task the dependency points at",
                createdAt = now,
                updatedAt = now,
            ).toEntity(owner.value),
        )
        sourceDb.taskDao().upsertTagCrossRef(TaskTagCrossRef(taskId = "task-good", tagId = "tag-real"))
        sourceDb.taskDao().upsertDependency(
            TaskDependencyCrossRef(taskId = "task-good", dependsOnTaskId = "task-real", verb = "BLOCKS"),
        )

        // The links that name a second row nobody has: a tag, a task and a tag
        // group. The link tables carry no foreign key, so the database keeps
        // them — and so does the archive, which is the point.
        sourceDb.taskDao().upsertTagCrossRef(TaskTagCrossRef(taskId = "task-good", tagId = "tag-absent"))
        sourceDb.taskDao().upsertDependency(
            TaskDependencyCrossRef(taskId = "task-good", dependsOnTaskId = "task-absent", verb = "BLOCKS"),
        )
        sourceDb.projectInheritedTagGroupDao().insert(
            ProjectInheritedTagGroupCrossRef(projectId = "project-orphan", tagGroupId = "group-absent"),
        )
    }

    // ── the round trip ────────────────────────────────────────────────────────

    /** The archive of the source account, written to a file. */
    private suspend fun export(): String {
        val path = File(fixture.directory(), "dangling-reference.zip").absolutePath
        val exported =
            exporter().export(
                exportOptions {
                    this.userId = owner
                    this.destPath = path
                    includeAttachments = false
                },
            )
        assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")
        return path
    }

    /** The restore of the archive into the empty account. */
    private suspend fun restore() {
        val path = export()
        val restored =
            importer().import(
                importOptions {
                    sourcePath = path
                    targetUserId = owner
                },
            )
        assertTrue(
            restored.isSuccess,
            "the restore failed over a reference the archive does not carry: ${restored.exceptionOrNull()}",
        )
    }

    /** The exporter under test. */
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
            snapshot = RoomReadSnapshot(sourceDb),
            codec = JvmBackupCodec(),
            clock = Clock.System,
            fs = fs,
            cursors = BackupCursorStore(fs = fs, dir = File(fixture.directory(), "cursor").absolutePath),
            backupDir = fixture.directory().absolutePath,
        )

    /** The importer under test. */
    private fun importer() =
        BackupImporter(
            log = Logger(loggerConfigInit(CommonWriter()), "backup-dangling-reference"),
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
            attachmentStorage = AttachmentStorage(fs, File(fixture.directory(), "attachments").absolutePath),
            codec = JvmBackupCodec(),
            createFileSource = JvmFileSourceFactory(),
            tasksSettings = settings,
            unitOfWork = RoomUnitOfWork(targetDb),
        )
}
