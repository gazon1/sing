@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.backup

import co.touchlab.kermit.CommonWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.loggerConfigInit
import com.singularity.todo.core.attachments.AttachmentDao
import com.singularity.todo.core.attachments.AttachmentEntity
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSourceFactory
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The restore that fails halfway leaves nothing behind.
 *
 * ## What these tests are about
 *
 * A restore is one transaction: the base and the changes that follow it are
 * applied together or not at all. The importer used to take the database and
 * decide for itself whether to open a transaction, so a restore could be run
 * without one - and a restore without a transaction applies half of a chain and
 * stops there, leaving the account with a base and no changes, or with a
 * removal that half happened.
 *
 * ## How the failure is injected
 *
 * Where a real restore fails: a row that cannot be written at all. A chat
 * message hangs off its conversation by a foreign key, so a message whose
 * conversation the archive does not carry and the account does not hold
 * cannot be written, and the write that fails sits in the middle of the chain
 * - where the damage is.
 *
 * A note that belongs to a project the archive does not carry would not do:
 * a reference to a row that is not there is cleared, and the note comes back
 * on its own - see `BackupReferences`, which is the one rule every reference
 * the importer writes is resolved against.
 *
 * ## The files are a separate thing
 *
 * SQLite\u0027s rollback does not reach the disk. A restore that wrote the files
 * of its attachments and then failed leaves them behind, and a file that
 * nothing points at is an orphan nobody will ever clean up. So the last test
 * is about the disk, not about the rows.
 */
@Tag("slow")
@Tag("slow:data")
class BackupRestoreRollbackTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()
    private lateinit var db: AppDatabase

    private val owner = UserId("rollback-owner")

    private val fs = JvmFileSystem()
    private val settings = FakeTasksSettingsRepository()
    private val attachmentDir by lazy { File(fixture.directory(), "attachments").absolutePath }

    private val attachmentStorage by lazy {
        AttachmentStorage(
            fs,
            attachmentDir,
        )
    }
    private val now = Clock.System.now().toEpochMilliseconds()

    @BeforeEach
    fun setUp() {
        db = fixture.database()
    }

    /**
     * A change that fails takes the base and the changes before it with it.
     *
     * The base holds a row, the first change holds another, and the second
     * change fails. Nothing of the chain may survive: the account is either
     * the account it was, or the account the chain describes.
     */
    @Test
    fun `a change that fails rolls the base and the changes before it back`() =
        runTest {
            val base = writeArchive(payload(tasks = listOf(taskRow("task-1"))), "base.zip")
            val first = delta(payload(tasks = listOf(taskRow("task-2"))))
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(first, failing))

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                emptyList(),
                db
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
                "a failed restore leaves none of the chain behind",
            )
        }

    /** The failure in the last change takes the whole chain with it. */
    @Test
    fun `a failure in the last change rolls the whole chain back`() =
        runTest {
            val base = writeArchive(payload(tasks = listOf(taskRow("task-1"))), "base.zip")
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(failing))

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                emptyList(),
                db
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
                "the base is rolled back with the change that failed",
            )
        }

    /**
     * The rows the account already had are not touched by a failed restore.
     *
     * A restore that keeps the rows that are there leaves them alone, and a
     * restore that fails leaves them alone too: "keep what is there" is a
     * promise about the account, and a failed restore is not a reason to
     * break it.
     */
    @Test
    fun `the rows the account already has survive a failed restore`() =
        runTest {
            restore(writeArchive(payload(tasks = listOf(taskRow("task-1", "the account\u0027s row"))), "seed.zip"))

            val base =
                writeArchive(
                    payload(tasks = listOf(taskRow("task-1", "the archive\u0027s row"), taskRow("task-2"))),
                    "base.zip",
                )
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(failing), keepExisting = true)

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                listOf("task-1"),
                db
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
                "the row the account had is still there, and the archive\u0027s new row is not",
            )
            assertEquals(
                "the account\u0027s row",
                db
                    .taskDao()
                    .listAllForUser(owner.value)
                    .single()
                    .title,
                "a failed restore does not overwrite the row the account had",
            )
        }

    /**
     * A failed restore leaves no link and no removal behind.
     *
     * The base carries a link and a removal, and the change that follows it
     * fails. The link table and the removed row are both back where they
     * were: a removal that half happened is a row that is gone from one
     * device and still there on the other.
     */
    @Test
    fun `a failed restore leaves no link rows and no removals behind`() =
        runTest {
            restore(
                writeArchive(
                    payload(tasks = listOf(taskRow("task-0")), tags = listOf(tagRow("tag-1"))),
                    "seed.zip",
                ),
            )

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        tags = listOf(tagRow("tag-1")),
                        taskTags = listOf(TaskTagDto(taskId = "task-1", tagId = "tag-1")),
                        removals = mapOf(BackupEntityKind.TASKS to listOf("task-0")),
                    ),
                    "base.zip",
                )
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(failing))

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                listOf("task-0"),
                db
                    .taskDao()
                    .listAllForUser(owner.value)
                    .map { it.id }
                    .sorted(),
                "the removal is rolled back with the rest of the chain",
            )
            assertEquals(
                emptyList(),
                db.taskDao().listAllTagsForUser(owner.value),
                "the link is rolled back with the rest of the chain",
            )
        }

    /**
     * The files a failed restore wrote are given back.
     *
     * The rows go back, but the files do not: SQLite\u0027s rollback does not
     * reach the disk. A file that nothing points at is an orphan, and an
     * orphan is a file nobody will ever clean up.
     */
    @Test
    fun `the files a failed restore wrote are given back`() =
        runTest {
            val bytes = "the bytes of the attachment".encodeToByteArray()
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes(bytes)

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(failing))

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                emptyList(),
                db.attachmentDao().listAllForUser(owner.value).map { it.id },
                "the row is rolled back",
            )
            assertFalse(
                attachmentStorage.fileExists(attachmentStorage.localPathFor("task-1", "attachment-1", "")),
                "the file the failed restore wrote is given back: nothing points at it any more",
            )
        }

    /**
     * A cancelled restore gives the files back.
     *
     * A cancelled coroutine is not a failed one: what was written before the
     * cancellation stays written unless something gives it back. The
     * compensation therefore runs where it runs on both paths - a finally,
     * under NonCancellable - and not only in the branch that handles a
     * failure.
     */
    @Test
    fun `a cancelled restore gives the files back`() =
        runTest {
            val bytes = "the bytes of the attachment".encodeToByteArray()
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes(bytes)

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )
            val change = delta(payload(notes = listOf(noteRow())))

            val job =
                launch {
                    importer(cancelOnAttachment = true)
                        .import(
                            ImportOptions(
                                sourcePath = base,
                                targetUserId = owner,
                                entries = listOf(change),
                            ),
                        )
                }
            job.join()

            assertTrue(job.isCancelled, "the restore was cancelled")
            assertEquals(
                emptyList(),
                db.attachmentDao().listAllForUser(owner.value).map { it.id },
                "the row is rolled back with the rest of the chain",
            )
            assertFalse(
                attachmentStorage.fileExists(attachmentStorage.localPathFor("task-1", "attachment-1", "")),
                "the file the cancelled restore wrote is given back",
            )
        }

    /**
     * A failed restore puts the file it overwrote back.
     *
     * The account had a file for this attachment, and the archive carries
     * another one under the same name. The restore writes the archive's file
     * over the account's, and then a change fails. The row goes back - but
     * the file does not, unless the restore takes a copy of it before it
     * writes: the account is left with a file the database no longer
     * describes.
     */
    @Test
    fun `a failed restore puts the file it overwrote back`() =
        runTest {
            val accountBytes = "the bytes the account had".encodeToByteArray()
            val archiveBytes = "the bytes the archive carries".encodeToByteArray()
            val accountPath =
                attachmentStorage
                    .saveBytes("task-1", "attachment-1", accountBytes, "")
                    .getOrThrow()
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes(archiveBytes)

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )
            val failing = delta(payload(chatMessages = listOf(messageWithoutItsConversation())))

            val restored = restore(base, entries = listOf(failing))

            assertTrue(
                restored.isFailure,
                "the restore must fail: the message hangs off a conversation that is not there",
            )
            assertEquals(
                accountBytes.toList(),
                fs.readBytes(accountPath).toList(),
                "the file the account had is back: the archive's file does not replace it",
            )
        }

    // \u2500\u2500 the fixture \u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500

    /**
     * The copy of a file the account already has is taken inside the
     * transaction.
     *
     * A copy is a snapshot of the file as the account has it, and the
     * account has it as the last restore that landed left it. A snapshot
     * taken before the transaction can be a snapshot of a file another
     * restore has replaced in the meantime - and the restore that fails
     * would put that stale file back where the account's newest one was.
     *
     * The transaction is what serializes the restores, so the copy belongs
     * inside it. The test watches where the copy happens.
     */
    @Test
    fun `the copy of a file the account already has is taken inside the transaction`() =
        runTest {
            val accountBytes = "the bytes the account had".encodeToByteArray()
            attachmentStorage.saveBytes("task-1", "attachment-1", accountBytes, "")
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes("the bytes of the archive".encodeToByteArray())

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )

            val events = mutableListOf<String>()
            val restored =
                importer(
                    storage = AttachmentStorage(RecordingFileSystem(fs, events), attachmentDir),
                    unitOfWork = RecordingUnitOfWork(RoomUnitOfWork(db), events),
                ).import(
                    ImportOptions(
                        sourcePath = base,
                        targetUserId = owner,
                    ),
                )

            assertTrue(restored.isSuccess, "the restore must land: ${restored.exceptionOrNull()}")
            val begin = events.indexOf("begin")
            val copy = events.indexOf("copy")
            val end = events.indexOf("end")
            assertTrue(begin >= 0 && end > begin, "the restore runs in a transaction: $events")
            assertTrue(
                copy > begin && copy < end,
                "the copy is taken inside the transaction, where the restores are serialized: $events",
            )
        }

    @Test
    fun `a restore holds the path lock until its transaction commits`() =
        runTest {
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes("the bytes of the archive".encodeToByteArray())
            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )
            val reachedEnd = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val restored =
                async {
                    importer(
                        unitOfWork = GatedUnitOfWork(RoomUnitOfWork(db), reachedEnd, finish),
                    ).import(
                        ImportOptions(
                            sourcePath = base,
                            targetUserId = owner,
                        ),
                    )
                }

            reachedEnd.await()
            val acquired = CompletableDeferred<Unit>()
            val contender =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    AttachmentStorage.pathLock.withLock { acquired.complete(Unit) }
                }
            assertFalse(
                acquired.isCompleted,
                "another path operation acquired the lock while the restore transaction was open",
            )

            finish.complete(Unit)
            assertTrue(restored.await().isSuccess, "the restore must land once the transaction commits")
            contender.join()
            assertTrue(acquired.isCompleted, "the path lock is released after the commit")
        }

    /**
     * A restore whose attachment write fails leaves the account's file and
     * row as they were.
     *
     * The account had a file for this attachment, and the archive carries
     * another one under the same name. The write of the archive's bytes dies
     * halfway - and a write that dies halfway may not take the account's
     * file with it: the file the account had is still there, whole, and the
     * row that points at it still points at it.
     *
     * The restore itself carries on: the attachment that could not be written
     * is reported as missing, and the rest of the archive lands.
     */
    @Test
    fun `a restore whose attachment write fails leaves the account's file and row as they were`() =
        runTest {
            val accountBytes = "the bytes the account had".encodeToByteArray()
            val accountPath =
                attachmentStorage
                    .saveBytes("task-1", "attachment-1", accountBytes, "")
                    .getOrThrow()
            db.attachmentDao().upsert(
                AttachmentEntity(
                    id = "attachment-1",
                    taskId = "task-1",
                    userId = owner.value,
                    type = "file",
                    localPath = accountPath,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val source = File(fixture.directory(), "attachment-1.dat")
            source.writeBytes("the bytes of the archive".encodeToByteArray())

            val base =
                writeArchive(
                    payload(
                        tasks = listOf(taskRow("task-1")),
                        attachments = listOf(attachmentRow()),
                    ),
                    "base.zip",
                    attachments = listOf("attachment-1.dat" to source.absolutePath),
                )

            val restored =
                importer(
                    storage = AttachmentStorage(PartiallyFailingWriteFileSystem(fs), attachmentDir),
                ).import(
                    ImportOptions(
                        sourcePath = base,
                        targetUserId = owner,
                    ),
                )

            assertTrue(restored.isSuccess, "the restore carries on: ${restored.exceptionOrNull()}")
            assertEquals(
                listOf("attachment-1"),
                restored.getOrThrow().missingAttachmentIds,
                "the attachment that could not be written is reported as missing",
            )
            assertEquals(
                accountBytes.toList(),
                fs.readBytes(accountPath).toList(),
                "the file the account had is still there, byte for byte: the failed write did not touch it",
            )
            val row =
                db
                    .attachmentDao()
                    .listAllForUser(owner.value)
                    .single()
            assertEquals(
                accountPath,
                row.localPath,
                "the row the account had still points at the file that is there",
            )
        }

    /** A task row of the archive. */
    private fun taskRow(
        id: String,
        title: String = "A task",
    ) = TaskDto(id = id, title = title, createdAt = now, updatedAt = now)

    /** A tag row of the archive. */
    private fun tagRow(id: String) = TagDto(id = id, name = "A tag", color = 0, createdAt = now, updatedAt = now)

    /** The attachment row of the archive; the bytes travel beside it. */
    private fun attachmentRow() =
        AttachmentDto(
            id = "attachment-1",
            taskId = "task-1",
            type = "file",
            createdAt = now,
            updatedAt = now,
        )

    /** A note of the archive. */
    private fun noteRow() =
        NoteDto(
            id = "note-1",
            title = "A note",
            projectId = null,
            createdAt = now,
            updatedAt = now,
        )

    /**
     * A message that hangs off a conversation the archive does not carry.
     *
     * The row cannot be written: the message hangs off the conversation by a
     * foreign key, and there is no conversation to hang it off. The importer
     * refuses the payload rather than repairing it — a message whose
     * conversation is missing is a word of the archive that would be lost on
     * the way in.
     *
     * A note whose project is missing would not do: a reference to a row that
     * is not there is cleared, and the note comes back on its own — see
     * `BackupReferences`.
     */
    private fun messageWithoutItsConversation() =
        ChatMessageDto(
            id = "message-1",
            conversationId = "conversation-missing",
            content = "A message without its conversation",
            position = 0,
            createdAt = now,
            updatedAt = now,
        )

    /** The payload of the archive or of one change. */
    private fun payload(
        tasks: List<TaskDto> = emptyList(),
        notes: List<NoteDto> = emptyList(),
        tags: List<TagDto> = emptyList(),
        taskTags: List<TaskTagDto> = emptyList(),
        removals: Map<BackupEntityKind, List<String>> = emptyMap(),
        attachments: List<AttachmentDto> = emptyList(),
        chatMessages: List<ChatMessageDto> = emptyList(),
    ) = BackupPayload(
        schemaVersion = BackupFormat.json_schema_version,
        tasks = tasks,
        notes = notes,
        tags = tags,
        taskTags = taskTags,
        removals = removals,
        attachments = attachments,
        chatMessages = chatMessages,
    )

    // \u2500\u2500 the archive \u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500

    /** The archive that carries [payload], written at [name], and its path. */
    private suspend fun writeArchive(
        payload: BackupPayload,
        name: String,
        attachments: List<Pair<String, String>> = emptyList(),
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
                attachments,
                path,
                fs,
            )
        assertTrue(written.isSuccess, "the archive was not written: ${written.exceptionOrNull()}")
        return path
    }

    /** A change, as the bytes the importer reads. */
    private fun delta(payload: BackupPayload): ByteArray =
        StableJson
            .encodeToString(
                BackupDelta.serializer(),
                BackupDelta(
                    schemaVersion = BackupFormat.json_schema_version,
                    cursor = now,
                    payload = payload,
                ),
            ).encodeToByteArray()

    // \u2500\u2500 the restore \u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500

    /** The restore under test. */
    private fun importer(
        cancelOnAttachment: Boolean = false,
        storage: AttachmentStorage = attachmentStorage,
        unitOfWork: UnitOfWork = RoomUnitOfWork(db),
    ) = BackupImporter(
        log = Logger(loggerConfigInit(CommonWriter()), "backup-rollback"),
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
        attachmentDao =
            if (cancelOnAttachment) {
                CancellingAttachmentDao(db.attachmentDao())
            } else {
                db.attachmentDao()
            },
        annotationDao = db.annotationDao(),
        chatConversationDao = db.chatConversationDao(),
        chatMessageDao = db.chatMessageDao(),
        attachmentStorage = storage,
        codec = JvmBackupCodec(),
        createFileSource = JvmFileSourceFactory(),
        tasksSettings = settings,
        unitOfWork = unitOfWork,
    )

    /** Restores the archive at [path] with the changes that follow it. */
    private suspend fun restore(
        path: String,
        entries: List<ByteArray> = emptyList(),
        keepExisting: Boolean = false,
    ): Result<RestoreResult> =
        importer().import(
            ImportOptions(
                sourcePath = path,
                targetUserId = owner,
                entries = entries,
                keepExistingRows = keepExisting,
            ),
        )

    /**
     * The attachment rows of the restore, and the cancellation that follows
     * the first of them.
     *
     * The cancellation is the point: it arrives while the transaction is open
     * and after the file of the attachment is on the disk, which is exactly
     * the window the compensation has to cover.
     */
    private class CancellingAttachmentDao(private val delegate: AttachmentDao) : AttachmentDao by delegate {
        override suspend fun upsert(entity: AttachmentEntity) {
            delegate.upsert(entity)
            currentCoroutineContext().cancel(CancellationException("the restore was cancelled"))
        }
    }

    /**
     * A file system that writes down what it is asked to write.
     *
     * The copy of a file the account already has is the write that matters
     * here: it is the snapshot the compensation depends on, and where it
     * happens says whether it is a snapshot of the account as it is now.
     */
    private class RecordingFileSystem(private val delegate: FileSystem, private val events: MutableList<String>) :
        FileSystem by delegate {
        override fun openWrite(path: String): ByteSink {
            if (path.contains(".restore")) events += "copy"
            return delegate.openWrite(path)
        }
    }

    /**
     * A file system whose whole-file writes die halfway.
     *
     * The write puts a few bytes on the disk and then gives up - the shape of
     * a disk that runs out of room in the middle of a file. Only the writes
     * of a file that is written under a name of its own fail: the copy of the
     * account's file is taken in pieces, and that copy has to work for the
     * restore to reach the write at all.
     */
    private class PartiallyFailingWriteFileSystem(private val delegate: FileSystem) : FileSystem by delegate {
        override suspend fun writeBytes(
            path: String,
            data: ByteArray,
        ) {
            if (!path.contains(".part-")) {
                delegate.writeBytes(path, data)
                return
            }
            delegate.writeBytes(path, data.copyOf(minOf(3, data.size)))
            throw IOException("the disk gave up on " + path)
        }
    }

    /**
     * A transaction that writes down when it opens and when it closes.
     */
    private class RecordingUnitOfWork(private val delegate: UnitOfWork, private val events: MutableList<String>) :
        UnitOfWork {
        override suspend fun <R> write(block: suspend () -> R): R {
            events += "begin"
            try {
                return delegate.write(block)
            } finally {
                events += "end"
            }
        }

        override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R {
            events += "begin"
            try {
                return delegate.writeWithAfterCommit(block)
            } finally {
                events += "end"
            }
        }
    }

    /** A transaction that stays open after its block, before the commit. */
    private class GatedUnitOfWork(
        private val delegate: UnitOfWork,
        private val reachedEnd: CompletableDeferred<Unit>,
        private val finish: CompletableDeferred<Unit>,
    ) : UnitOfWork {
        override suspend fun <R> write(block: suspend () -> R): R =
            delegate.write {
                val result = block()
                reachedEnd.complete(Unit)
                finish.await()
                result
            }

        override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R =
            delegate.writeWithAfterCommit { register ->
                val result = block(register)
                reachedEnd.complete(Unit)
                finish.await()
                result
            }
    }
}
