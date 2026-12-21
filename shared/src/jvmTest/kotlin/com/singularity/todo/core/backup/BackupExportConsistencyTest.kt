package com.singularity.todo.core.backup

import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.ProjectDao
import com.singularity.todo.core.database.ProjectEntity
import com.singularity.todo.core.database.ProjectInheritedTagGroupCrossRef
import com.singularity.todo.core.database.ReadSnapshot
import com.singularity.todo.core.database.RoomReadSnapshot
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.TagGroupEntity
import com.singularity.todo.core.database.TaskDao
import com.singularity.todo.core.database.TaskDependencyCrossRef
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.database.TaskTagCrossRef
import com.singularity.todo.core.files.ByteSource
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.feature.ai.chat.data.ChatConversationEntity
import com.singularity.todo.feature.ai.chat.data.ChatMessageEntity
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The archive is a picture of one moment of the account.
 *
 * ## What is at stake
 *
 * The export used to read its tables one after another, each on its own: the
 * archive held twenty moments, and a link read after the row it names could
 * name a row the archive does not carry. A restore writes such a link as it
 * is — a row that hangs off nothing — and nobody is told.
 *
 * So the export reads the account in one snapshot, and refuses an archive
 * whose links do not resolve. The refusal is visible and it costs nothing:
 * the archive that was there before stays there.
 *
 * ## How the race is staged
 *
 * The write happens inside the read: the task DAO the export is given writes
 * a task and its tag as soon as the export has read the tasks. The write is
 * committed before the next read, so a read that does not share the snapshot
 * sees the new link and not the new task. There is no sleep in here and no
 * timing to be lucky about — the write is placed between two reads, not in
 * the middle of a wait.
 */
@Tag("fast")
class BackupExportConsistencyTest {
    private val fixtureLazy = lazy { DatabaseTestFixture.onDisk() }
    private val fixture: DatabaseTestFixture by fixtureLazy

    private val owner = UserId("consistency-user")

    private val fs = JvmFileSystem()

    @AfterTest
    fun tearDown() {
        if (fixtureLazy.isInitialized()) fixture.close()
    }

    @Test
    fun `dependencies are ordered by their full key`() =
        runTest {
            val db = fixture.database()
            val dao = db.taskDao()
            dao.upsert(task("task-1"))
            dao.upsert(task("task-2"))
            dao.upsertDependency(TaskDependencyCrossRef("task-1", "task-2", "BLOCKS"))
            dao.upsertDependency(TaskDependencyCrossRef("task-1", "task-2", "FOLLOWS_UP"))
            val reversed =
                object : TaskDao by dao {
                    override suspend fun listAllDependenciesForUser(userId: String): List<TaskDependencyCrossRef> =
                        dao.listAllDependenciesForUser(userId).sortedByDescending { it.verb }
                }

            val destPath = File(fixture.directory(), "dependency-order.zip").absolutePath
            exporter(db = db, snapshot = RoomReadSnapshot(db), taskDao = reversed)
                .export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                ).getOrThrow()

            assertEquals(listOf("BLOCKS", "FOLLOWS_UP"), readPayload(destPath).taskDependencies.map { it.verb })
        }

    /**
     * The account is read in one snapshot, so a write that lands while the
     * export runs is invisible to every read of it.
     */
    @Test
    fun `the export reads the account in one snapshot`() =
        runTest {
            val db = fixture.database()
            val writer = fixture.anotherInstance()
            seedTaskWithTag(db, "task-1", "tag-1")

            val exporter =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    taskDao =
                        SpyTaskDao(db.taskDao()) {
                            // The account moves while the export reads it.
                            seedTaskWithTag(writer, "task-2", "tag-2")
                        },
                )

            val destPath = File(fixture.directory(), "one-moment.zip").absolutePath
            val exported =
                exporter.export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val payload = readPayload(destPath)
            assertTrue(
                db.taskDao().listAllForUser(owner.value).any { it.id == "task-2" },
                "the write must have landed, or the export was never in a race with it",
            )
            assertEquals(
                listOf("task-1"),
                payload.tasks.map { it.id },
                "the export must not read the tasks at one moment and the links at another",
            )
            assertEquals(
                listOf("task-1" to "tag-1"),
                payload.taskTags.map { it.taskId to it.tagId },
                "the archive must not carry a link to a task it does not carry",
            )
        }

    /**
     * An archive that does not hold together is refused, and the archive that
     * was there before stays there.
     */
    @Test
    fun `an export whose links do not resolve is refused and the previous archive stays`() =
        runTest {
            val db = fixture.database()
            val writer = fixture.anotherInstance()
            seedTaskWithTag(db, "task-1", "tag-1")
            val destPath = File(fixture.directory(), "previous.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            // The same export, but the reads do not share one snapshot: the
            // link is read after the write and the task before it.
            val split =
                exporter(
                    db = db,
                    snapshot = PassThroughSnapshot(),
                    taskDao =
                        SpyTaskDao(db.taskDao()) {
                            seedTaskWithTag(writer, "task-2", "tag-2")
                        },
                )
            val second =
                split.export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )

            assertTrue(second.isFailure, "the export must refuse an archive that does not hold together")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(second.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("task-2") },
                "the refusal must name the link that does not resolve: ${error.problems}",
            )
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a refused export",
            )
        }

    /**
     * The archive restores into an account whose links resolve, and the
     * attachment comes back with its bytes.
     */
    @Test
    fun `the archive restores into an account whose links resolve`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAccount(db, file, bytes)

            val destPath = File(fixture.directory(), "account.zip").absolutePath
            val exported =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = true
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val restored = fixture.database("restored")
            val imported =
                chatImport(
                    db = restored,
                    directory = fixture.directory(),
                    sourcePath = destPath,
                    targetUserId = owner,
                    settings = FakeTasksSettingsRepository(),
                )
            assertTrue(imported.isSuccess, "the import failed: ${imported.exceptionOrNull()}")

            val taskIds = restored.taskDao().listAllForUser(owner.value).mapTo(mutableSetOf()) { it.id }
            val links = restored.taskDao().listAllTagsForUser(owner.value)
            assertEquals(listOf("task-1" to "tag-1"), links.map { it.taskId to it.tagId })
            assertTrue(
                links.all { it.taskId in taskIds },
                "the restored account holds a link to a task it does not have",
            )
            val attachment = restored.attachmentDao().getById("att-1", owner.value)
            assertNotNull(attachment, "the attachment was not restored")
            assertContentEquals(
                bytes,
                File(assertNotNull(attachment.localPath)).readBytes(),
                "the restored attachment is not the file that was archived",
            )
        }

    /**
     * A project and the tag group it inherits are read in one moment.
     *
     * The link is the same kind of link as the task's tag: the row that
     * hangs off a project, read after the project. A project that lands while
     * the export reads must not put a link to it into the archive.
     */
    @Test
    fun `a project and its inherited tag group are read in one moment`() =
        runTest {
            val db = fixture.database()
            val writer = fixture.anotherInstance()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAccount(db, file, bytes)

            val exporter =
                exporter(
                    db = db,
                    snapshot = RoomReadSnapshot(db),
                    projectDao =
                        SpyProjectDao(db.projectDao()) {
                            // The account moves while the export reads it.
                            seedProjectWithTagGroup(writer, "project-2", "group-2")
                        },
                )

            val destPath = File(fixture.directory(), "projects.zip").absolutePath
            val exported =
                exporter.export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val payload = readPayload(destPath)
            assertTrue(
                db.projectDao().listAllForUser(owner.value).any { it.id == "project-2" },
                "the write must have landed, or the export was never in a race with it",
            )
            assertEquals(
                listOf("project-1"),
                payload.projects.map { it.id },
                "the export must not read the projects at one moment and the links at another",
            )
            assertEquals(
                listOf("project-1" to "group-1"),
                payload.projectTagGroups.map { it.projectId to it.tagGroupId },
                "the archive must not carry a link to a project it does not carry",
            )
        }

    /**
     * A link to a project the archive does not carry is refused, and the
     * archive that was there before stays there.
     */
    @Test
    fun `an export whose project link does not resolve is refused and the previous archive stays`() =
        runTest {
            val db = fixture.database()
            val writer = fixture.anotherInstance()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAccount(db, file, bytes)
            val destPath = File(fixture.directory(), "previous-projects.zip").absolutePath

            val first =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(first.isSuccess, "the first export failed: ${first.exceptionOrNull()}")
            val before = File(destPath).readBytes()

            // The same export, but the reads do not share one snapshot: the
            // link is read after the write and the project before it.
            val split =
                exporter(
                    db = db,
                    snapshot = PassThroughSnapshot(),
                    projectDao =
                        SpyProjectDao(db.projectDao()) {
                            seedProjectWithTagGroup(writer, "project-2", "group-2")
                        },
                )
            val second =
                split.export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )

            assertTrue(second.isFailure, "the export must refuse an archive that does not hold together")
            val error = assertIs<BackupPayloadError.InconsistentSnapshot>(second.exceptionOrNull())
            assertTrue(
                error.problems.any { it.contains("project-2") },
                "the refusal must name the link that does not resolve: ${error.problems}",
            )
            assertContentEquals(
                before,
                File(destPath).readBytes(),
                "the archive that was there before must survive a refused export",
            )
        }

    /**
     * The read transaction is closed before the attachment files are copied.
     *
     * The account's files can be big and the disk can be slow, and a
     * transaction that spans the copying holds the account's state for as
     * long as the copy takes. The order the export does things in is the
     * evidence: the reads are done, the transaction is closed, and only then
     * is a file read.
     *
     * ## How the order is witnessed
     *
     * The snapshot says when its transaction was closed — the event is
     * recorded *after* the delegate's transaction has ended, because inside
     * the block the transaction is still open — and the filesystem says when
     * the attachment's file was opened. The two events are the evidence, and
     * the test fails if the file is opened while the transaction is open.
     */
    @Test
    fun `the read transaction is closed before the attachment files are opened`() =
        runTest {
            val db = fixture.database()
            val bytes = "the bytes of the attachment".toByteArray()
            val file = File(fixture.directory(), "attachment.dat")
            file.writeBytes(bytes)
            seedAccount(db, file, bytes)

            val order = mutableListOf<String>()
            val exported =
                exporter(
                    db = db,
                    snapshot = RecordingSnapshot(RoomReadSnapshot(db), order),
                    fileSystem = RecordingFileSystem(fs, order, file.absolutePath),
                ).export(
                    exportOptions {
                        userId = owner
                        this.destPath = File(fixture.directory(), "order.zip").absolutePath
                        includeAttachments = true
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")

            val closed = order.indexOf("transaction-closed")
            val opened = order.indexOf("attachment-open")
            assertTrue(closed >= 0, "the export must read the account: $order")
            assertTrue(opened >= 0, "the export must copy the attachment: $order")
            assertTrue(
                closed < opened,
                "the transaction must not span the copying of the files: $order",
            )
            assertEquals(
                1,
                order.count { it == "attachment-open" },
                "the attachment must be read once, and once only: $order",
            )
        }

    /**
     * The transcript keeps its own semantics inside the wider snapshot.
     *
     * The transcript was the one pair the export read together before the
     * account was read as a whole, and it was checked: a message whose
     * conversation the profile does not hold has nowhere to hang off, and an
     * archive that carries it cannot be restored. The wider snapshot did not
     * change that, and this says so: a transcript that holds together goes
     * into the archive, and one that does not is refused before anything is
     * written.
     */
    @Test
    fun `the transcript keeps its own semantics inside the wider snapshot`() =
        runTest {
            val db = fixture.database()
            val destPath = File(fixture.directory(), "transcript.zip").absolutePath

            db.chatConversationDao().upsertConversation(
                ChatConversationEntity(
                    id = "conversation-1",
                    userId = owner.value,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
            db.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "message-1",
                    conversationId = "conversation-1",
                    userId = owner.value,
                    role = "User",
                    content = "hello",
                    status = "Completed",
                    position = 0,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )

            val exported =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(exported.isSuccess, "the export failed: ${exported.exceptionOrNull()}")
            val payload = readPayload(destPath)
            assertEquals(listOf("conversation-1"), payload.chatConversations.map { it.id })
            assertEquals(listOf("message-1"), payload.chatMessages.map { it.id })

            // A message of another conversation: the foreign key checks the id
            // and not the owner, so the row stands, and the transcript of this
            // profile does not hold it.
            db.chatConversationDao().upsertConversation(
                ChatConversationEntity(
                    id = "conversation-of-another-profile",
                    userId = "another-profile",
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )
            db.chatMessageDao().insertMessage(
                ChatMessageEntity(
                    id = "message-2",
                    conversationId = "conversation-of-another-profile",
                    userId = owner.value,
                    role = "User",
                    content = "hello",
                    status = "Completed",
                    position = 0,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            )

            val refused =
                exporter(db = db, snapshot = RoomReadSnapshot(db)).export(
                    exportOptions {
                        userId = owner
                        this.destPath = destPath
                        includeAttachments = false
                    },
                )
            assertTrue(refused.isFailure, "the export must refuse a transcript that does not hold together")
            assertIs<BackupPayloadError.InvalidChatTranscript>(refused.exceptionOrNull())
        }

    // ── the harness ───────────────────────────────────────────────────────────

    /** The exporter, reading the account of [db]. */
    private fun exporter(
        db: AppDatabase,
        snapshot: ReadSnapshot,
        taskDao: TaskDao = db.taskDao(),
        projectDao: ProjectDao = db.projectDao(),
        codec: BackupCodec = JvmBackupCodec(),
        fileSystem: FileSystem = fs,
    ): BackupExporter =
        BackupExporter(
            taskDao = taskDao,
            noteDao = db.noteDao(),
            projectDao = projectDao,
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
            cursors = BackupCursorStore(fs = fs, dir = File(fixture.directory(), "cursor").absolutePath),
            backupDir = fixture.directory().absolutePath,
        )

    /** A task and the tag that hangs off it. */
    private suspend fun seedTaskWithTag(
        db: AppDatabase,
        taskId: String,
        tagId: String,
    ) {
        db.taskDao().upsert(task(taskId))
        db.tagDao().upsert(
            TagEntity(
                id = tagId,
                userId = owner.value,
                name = tagId,
                nameNormalized = tagId,
                color = 0,
                createdAt = 1L,
                updatedAt = 1L,
                deletedAt = null,
            ),
        )
        db.taskDao().upsertTagCrossRef(TaskTagCrossRef(taskId = taskId, tagId = tagId))
    }

    /** A project and the tag group it inherits. */
    private suspend fun seedProjectWithTagGroup(
        db: AppDatabase,
        projectId: String,
        tagGroupId: String,
    ) {
        db.projectDao().upsert(
            ProjectEntity(
                id = projectId,
                userId = owner.value,
                name = projectId,
                color = 0,
                icon = null,
                description = null,
                createdAt = 1L,
                updatedAt = 1L,
                dueDate = null,
                team = null,
                deletedAt = null,
                parentId = null,
                externalId = null,
            ),
        )
        db.tagGroupDao().upsert(
            TagGroupEntity(
                id = tagGroupId,
                userId = owner.value,
                name = tagGroupId,
                color = 0,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        db.projectInheritedTagGroupDao().insert(
            ProjectInheritedTagGroupCrossRef(projectId = projectId, tagGroupId = tagGroupId),
        )
    }

    /**
     * The account the round trip restores: a task with a tag, a task with a
     * dependency, a project with an inherited tag group, and an attachment
     * with its bytes on the disk.
     */
    private suspend fun seedAccount(
        db: AppDatabase,
        file: File,
        bytes: ByteArray,
    ) {
        seedTaskWithTag(db, "task-1", "tag-1")
        db.taskDao().upsert(task("task-2"))
        db.taskDao().upsertDependency(
            TaskDependencyCrossRef(taskId = "task-1", dependsOnTaskId = "task-2"),
        )
        db.projectDao().upsert(
            ProjectEntity(
                id = "project-1",
                userId = owner.value,
                name = "project-1",
                color = 0,
                icon = null,
                description = null,
                createdAt = 1L,
                updatedAt = 1L,
                dueDate = null,
                team = null,
                deletedAt = null,
                parentId = null,
                externalId = null,
            ),
        )
        db.tagGroupDao().upsert(
            TagGroupEntity(
                id = "group-1",
                userId = owner.value,
                name = "group-1",
                color = 0,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        db.projectInheritedTagGroupDao().insert(
            ProjectInheritedTagGroupCrossRef(projectId = "project-1", tagGroupId = "group-1"),
        )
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
                checksum = BackupDomain.sha256Hex(bytes),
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

    /** The archive's payload, as it was written. */
    private suspend fun readPayload(path: String): BackupPayload {
        val read = JvmBackupCodec().import(path, fs).getOrThrow()
        val manifest =
            StableJson.decodeFromString(
                BackupManifest.serializer(),
                read.manifestBytes.decodeToString(),
            )
        // The way the restore reads it: the manifest says which encoding the
        // payload is in, the version says which entry carries it, and the
        // reader is routed by that and by nothing else.
        return BackupPayloadReader.decode(manifest, BackupPayloadLocator.payloadBytes(manifest, read.payloadEntries))
    }
}

/**
 * A task DAO that writes to the account as soon as the export has read the
 * tasks — the race, placed between two reads instead of waited for.
 */
private class SpyTaskDao(private val real: TaskDao, private val onTasksRead: suspend () -> Unit) : TaskDao by real {
    override suspend fun listAllForUser(userId: String): List<TaskEntity> {
        val rows = real.listAllForUser(userId)
        onTasksRead()
        return rows
    }
}

/**
 * A project DAO that writes to the account as soon as the export has read
 * the projects — the same race, on the other side of the archive.
 */
private class SpyProjectDao(private val real: ProjectDao, private val onProjectsRead: suspend () -> Unit) :
    ProjectDao by real {
    override suspend fun listAllForUser(userId: String): List<ProjectEntity> {
        val rows = real.listAllForUser(userId)
        onProjectsRead()
        return rows
    }
}

/**
 * A snapshot that says when its transaction was closed.
 *
 * The event is recorded after the delegate's `read` has returned: inside the
 * block the transaction is still open, so an event recorded there would say
 * that the *reads* are done — which is a different thing from saying that
 * the transaction is closed.
 */
private class RecordingSnapshot(private val delegate: ReadSnapshot, private val order: MutableList<String>) :
    ReadSnapshot {
    override suspend fun <R> read(block: suspend () -> R): R {
        val result = delegate.read(block)
        order += "transaction-closed"
        return result
    }
}

/**
 * A filesystem that says when the attachment's file was opened.
 *
 * The event is recorded where the bytes are actually asked for, not where
 * the copy starts: a codec that says it started copying has said nothing
 * about the file, and a test that watches the codec cannot tell a copy that
 * read the file from one that did not.
 */
private class RecordingFileSystem(
    private val delegate: FileSystem,
    private val order: MutableList<String>,
    private val watched: String,
) : FileSystem by delegate {
    override fun openRead(path: String): ByteSource {
        if (path == watched) {
            order += "attachment-open"
        }
        return delegate.openRead(path)
    }
}

/** A read snapshot that does not isolate: every read is its own moment. */
private class PassThroughSnapshot : ReadSnapshot {
    override suspend fun <R> read(block: suspend () -> R): R = block()
}
