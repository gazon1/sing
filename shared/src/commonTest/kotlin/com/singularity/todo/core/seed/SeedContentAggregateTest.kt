package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.annotation.AttachmentAnnotation
import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.ByteSource
import com.singularity.todo.core.files.FileStat
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.test.fakes.FakeAttachmentAnnotationRepository
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.MapFileSystem
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The content of a seeded task is one thing, and it is taken back as one thing.
 *
 * The writers behind the content each take back their own failure. What this
 * test holds is the take-back of the writes that *landed* when a later write
 * did not: a seed that wrote a tag, a step and a file and then failed on the
 * note against the file must not leave the tag, the step and the file behind.
 * The profile then holds half a fixture, and the next run of the same flow
 * finds rows it did not write.
 *
 * Tag: `@Tag("fast")` — fakes and an in-memory file system, so it can never
 * outlive a second.
 */
@Tag("fast")
class SeedContentAggregateTest {
    private val currentUser = FakeProfileAwareCurrentUser()
    private val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
    private val notes: NotesRepository = FakeNotesRepository(currentUser = currentUser)
    private val projects: ProjectsRepository = FakeProjectsRepository(currentUser = currentUser)
    private val tags = FakeTagsRepository(currentUser = currentUser)
    private val checklist = FakeChecklistRepository()
    private val attachments = FakeAttachmentRepository(currentUser = currentUser)

    /** The files the seed has written — the map the file system writes into. */
    private val writtenFiles = mutableMapOf<String, ByteArray>()
    private val files = CutShortFileSystem(MapFileSystem(writtenFiles))
    private val storage = AttachmentStorage(files, "/attachments")
    private val annotations = FakeAttachmentAnnotationRepository(currentUser = currentUser)

    private val writer =
        SeedWriter(tasks, notes, projects, currentUser, seedTasks = tasks, reminderCleanup = testReminderCleanup())
    private val content =
        SeedContentWriter(
            tasks = tasks,
            tags = tags,
            checklist = checklist,
            attachments = attachments,
            storage = storage,
            annotations = annotations,
            currentUser = currentUser,
        )

    private val stamp = Instant.fromEpochMilliseconds(1_767_225_600_000)

    /** The content a link names: a tag, a step, a file and a note against the file. */
    private fun spec(
        tags: List<String> = listOf("Fresh"),
        checklist: List<String> = listOf("Fresh step"),
        fileName: String = "notes.txt",
        note: String = "a note about it",
    ): SeedContentSpec =
        SeedContentSpec(
            tags = tags,
            checklist = checklist,
            attachment =
                SeedAttachmentSpec(
                    fileName = fileName,
                    content = "$fileName\nSeeded attachment content.\n",
                ),
            annotation = SeedAnnotationSpec(quote = fileName, note = note),
        )

    @Test
    fun `a failure in the last write takes back everything the call made`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            annotations.failNextWrite = IllegalStateException("the note could not be written")

            assertFailsWith<IllegalStateException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(
                emptyList(),
                liveTagNames(),
                "the tag the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                tasks.getTagIds(taskId).first(),
                "the task is not left filed under a tag that is gone",
            )
            assertEquals(
                emptyList(),
                checklist.watchByTask(taskId.value).first(),
                "the step the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                attachments.watchByTask(taskId).first(),
                "the row the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                writtenFiles.keys.toList(),
                "the file the seed wrote is taken away — a file no row points at is litter",
            )
        }

    @Test
    fun `the content the account had is left the way it was`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            // What the account had before the seed ran.
            content.writeTags(taskId, listOf("Kept"))
            content.writeChecklistItems(taskId, listOf("Kept step"))
            val keptAttachment = content.writeTextAttachment(taskId, "notes.txt", "the account's bytes\n")
            content.writeAnnotation(keptAttachment, quote = "notes.txt", note = "the account's note")
            val keptRow = assertNotNull(attachments.get(keptAttachment))
            val keptPath = assertNotNull(keptRow.localPath)

            annotations.failNextWrite = IllegalStateException("the note could not be written")

            assertFailsWith<IllegalStateException> {
                content.writeContent(
                    taskId,
                    spec(
                        tags = listOf("Kept", "Fresh"),
                        checklist = listOf("Kept step", "Fresh step"),
                        note = "another note",
                    ),
                )
            }

            assertEquals(
                listOf("Kept"),
                liveTagNames(),
                "the tag the account had is left alone",
            )
            assertEquals(
                listOf("Kept"),
                tasks.getTagIds(taskId).first().map { id -> tagName(id) },
                "the filing the account had is left alone",
            )
            assertEquals(
                listOf("Kept step"),
                checklist.watchByTask(taskId.value).first().map { it.title },
                "the step the task already carried is left alone",
            )
            assertEquals(
                "the account's bytes\n",
                files.readBytes(keptPath).decodeToString(),
                "the file the account had is put back the way it was",
            )
            val row = assertNotNull(attachments.get(keptAttachment))
            assertEquals(keptRow.checksum, row.checksum, "the row says what the file holds")
            assertEquals(keptRow.createdAt, row.createdAt, "the row did not become a new row")
            assertEquals(keptRow.updatedAt, row.updatedAt, "the content was put back, and that is not a change")
            assertEquals(
                listOf("the account's note"),
                annotations.watchForAttachment(keptAttachment).first().map { it.note },
                "the note the account wrote is left alone",
            )
        }

    @Test
    fun `a write that is cut short by a cancellation takes back what the call made`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            annotations.failNextWrite = CancellationException("the seed was cut short")

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
            assertEquals(
                emptyList(),
                checklist.watchByTask(taskId.value).first(),
                "the step the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                attachments.watchByTask(taskId).first(),
                "the row the seed made is taken back",
            )
            assertEquals(emptyList(), writtenFiles.keys.toList(), "the file the seed wrote is taken away")
        }

    @Test
    fun `a seed that is cancelled between the writes takes back what it made`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            lateinit var job: Job
            // The seed is cut short while it writes the steps — the tag is
            // already on the device, and the file is not there yet.
            checklist.afterWrite = { job.cancel() }

            job =
                launch {
                    content.writeContent(taskId, spec())
                }
            job.join()

            assertTrue(job.isCancelled, "the seed was cut short")
            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
            assertEquals(
                emptyList(),
                checklist.watchByTask(taskId.value).first(),
                "the step the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                attachments.watchByTask(taskId).first(),
                "the row the seed made is taken back",
            )
            assertEquals(emptyList(), writtenFiles.keys.toList(), "the file the seed wrote is taken away")
        }

    /**
     * The tag the profile has under another spelling is the account's.
     *
     * The app finds a tag by the name with the case and the spaces forgotten,
     * so "work" and "Work" are the same word to it. A seed that made a tag of
     * its own for the other spelling would take the account's tag away when it
     * failed — the profile would lose a tag it had made before the seed ran.
     */
    @Test
    fun `a tag the profile has under another spelling is the account's`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            // What the account had before the seed ran, spelled its way.
            content.writeTags(taskId, listOf("Work"))
            annotations.failNextWrite = IllegalStateException("the note could not be written")

            assertFailsWith<IllegalStateException> {
                content.writeContent(
                    taskId,
                    spec(tags = listOf("work"), checklist = emptyList(), note = "another note"),
                )
            }

            assertEquals(listOf("Work"), liveTagNames(), "the tag the account had is left alone")
            assertEquals(
                listOf("Work"),
                tasks.getTagIds(taskId).first().map { id -> tagName(id) },
                "the filing the account had is left alone",
            )
        }

    /**
     * A cancellation is a failure of the seed, and the take-back's own failure
     * is carried by it.
     *
     * The take-back that cannot take the row away has to say so: the seed that
     * was cut short is the failure the caller sees, and the failure of the
     * take-back is information about that seed. A cancellation that swallowed it
     * would leave the profile with a row the seed could not remove and nobody
     * would know.
     */
    @Test
    fun `a cancellation the take-back cannot complete carries the take-back's failure`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            // The seed is cut short after the tag is made...
            annotations.failNextWrite = CancellationException("the seed was cut short")
            // ...and the take-back cannot take the tag away.
            tags.deleteOverride = Result.failure(IllegalStateException("the tag could not be taken away"))

            val cancellation =
                assertFailsWith<CancellationException> {
                    content.writeContent(taskId, spec())
                }

            assertTrue(
                cancellation.suppressed.any { it.message == "the tag could not be taken away" },
                "the failure of the take-back is carried by the cancellation",
            )
        }

    /** The names of the tags the profile holds — the trashed ones are not the profile's. */
    private suspend fun liveTagNames(): List<String> =
        tags
            .observeAll()
            .first()
            .filter { it.deletedAt == null }
            .map { it.name }

    /**
     * A tag the seed made and then lost the result of is taken back.
     *
     * The write is cut short *after* the database has committed: the row is
     * there, and the id the caller would have got never arrived. The seed has
     * to take the row back — the id was named before the write, so the seed
     * knows which row it wrote — or the profile holds a tag that no run of the
     * fixture wrote.
     */
    @Test
    fun `a tag the seed made and then lost the result of is taken back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            tags.afterCreate = { throw CancellationException("the seed was cut short") }

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
            assertEquals(
                emptyList(),
                tasks.getTagIds(taskId).first(),
                "the task is not left filed under a tag that is gone",
            )
        }

    /**
     * The filing the seed made and then lost the result of is taken back.
     *
     * The links are named before the write that adds them, for the same reason
     * the ids are: a write that is cut short after the links landed leaves a
     * task filed under a tag the seed is about to take away — and a link to a
     * tag that is gone is a link to nothing.
     */
    @Test
    fun `the filing the seed made and then lost the result of is taken back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            tasks.afterAddTags = { _, _ -> throw CancellationException("the seed was cut short") }

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(
                emptyList(),
                tasks.getTagIds(taskId).first(),
                "the task is not left filed under a tag the seed took away",
            )
            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
        }

    /**
     * A step the seed made and then lost the result of is taken back.
     *
     * The same moment as the tag: the row is committed, and the id the caller
     * would have got never arrived.
     */
    @Test
    fun `a step the seed made and then lost the result of is taken back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            checklist.afterWrite = { throw CancellationException("the seed was cut short") }

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(
                emptyList(),
                checklist.watchByTask(taskId.value).first(),
                "the step the seed made is taken back",
            )
            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
            assertEquals(emptyList(), writtenFiles.keys.toList(), "no file was written")
        }

    /**
     * The row of the file the seed made and then lost the result of is taken
     * back.
     *
     * The row and the file are two writes, and the row is the one that says the
     * file exists: a row that survived the write that was cut short is a row
     * that points at a file nobody wrote.
     */
    @Test
    fun `the row of the file the seed made and then lost the result of is taken back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            attachments.afterCreate = { throw CancellationException("the seed was cut short") }

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(
                emptyList(),
                attachments.watchByTask(taskId).first(),
                "the row the seed made is taken back",
            )
            assertEquals(emptyList(), writtenFiles.keys.toList(), "the file the seed wrote is taken away")
            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
        }

    /**
     * The note the seed made and then lost the result of is taken back.
     *
     * The note is found by what it says and where it points at: the note the
     * account wrote says something else, or points at another place, and a
     * note the account wrote is the account's.
     */
    @Test
    fun `the note the seed made and then lost the result of is taken back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            var written: AttachmentAnnotation? = null
            annotations.afterCreate = { note ->
                written = note
                throw CancellationException("the seed was cut short")
            }

            assertFailsWith<CancellationException> {
                content.writeContent(taskId, spec())
            }

            val attachmentId = assertNotNull(written).range.attachmentId
            assertEquals(
                emptyList(),
                annotations.watchForAttachment(attachmentId).first(),
                "the note the seed made is taken back",
            )
            assertEquals(emptyList(), writtenFiles.keys.toList(), "the file the seed wrote is taken away")
        }

    /**
     * The copy of the account's file is taken away when the write of the file
     * is cut short.
     *
     * The copy is taken before the file is written, and the write of the file
     * can be cut short before it writes anything: the copy is then a file the
     * profile grows on every failed seed, and nothing ever takes it away.
     */
    @Test
    fun `the copy of the account's file is taken away when the write of the file is cut short`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "the account's bytes\n")
            val path = assertNotNull(attachments.get(id)?.localPath)

            files.cutShort = true

            assertFailsWith<CancellationException> {
                content.writeTextAttachment(taskId, "notes.txt", "the fixture's bytes\n")
            }

            assertEquals(
                emptyList(),
                writtenFiles.keys.filter { it.contains(".scratch") },
                "the copy of the account's file is taken away",
            )
            assertEquals(
                "the account's bytes\n",
                files.readBytes(path).decodeToString(),
                "the file the account had is the file that is there",
            )
        }

    /** The name of the tag with this id. */
    private suspend fun tagName(id: TagId): String =
        tags
            .observeAll()
            .first()
            .first { it.id == id }
            .name

    /**
     * The task stays when the content cannot be written.
     *
     * The take-back is of the *content*: the tag, the step, the file and the
     * note are taken back, and the task is not. The content hangs on the task,
     * so the task is written first - and the task may have been there before
     * the seed ran, in which case taking it back would take away a row the
     * account had. The seed therefore promises the take-back of the content,
     * and not the take-back of the whole fixture.
     */
    @Test
    fun `the task stays when the content cannot be written`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            annotations.failNextWrite = IllegalStateException("the note could not be written")

            assertFailsWith<IllegalStateException> {
                content.writeContent(taskId, spec())
            }

            assertEquals(
                listOf("BackupTask"),
                tasks.observeAll().first().map { it.title },
                "the task the seed wrote is still there — the take-back is of the content, not of the task",
            )
            assertEquals(emptyList(), liveTagNames(), "the tag the seed made is taken back")
            assertEquals(
                emptyList(),
                checklist.watchByTask(taskId.value).first(),
                "the step the seed made is taken back",
            )
            assertEquals(
                emptyList(),
                attachments.watchByTask(taskId).first(),
                "the row the seed made is taken back",
            )
            assertEquals(emptyList(), writtenFiles.keys.toList(), "the file the seed wrote is taken away")
        }
}

/**
 * A file system whose write of the seed's file can be cut short.
 *
 * The flag stands for the driver noticing that the scope is gone: the write of
 * the file is cut short before it writes anything, and the copy the seed keeps
 * of the account's file — taken before the write — is left behind.
 */
private class CutShortFileSystem(private val delegate: MapFileSystem) : FileSystem {
    /** Whether the next write of a file is cut short. */
    var cutShort: Boolean = false

    override suspend fun readBytes(path: String): ByteArray = delegate.readBytes(path)

    override suspend fun writeBytes(
        path: String,
        data: ByteArray,
    ) {
        if (cutShort) throw CancellationException("the write of the file was cut short")
        delegate.writeBytes(path, data)
    }

    override suspend fun move(
        from: String,
        to: String,
    ) = delegate.move(from, to)

    override suspend fun delete(path: String): Boolean = delegate.delete(path)

    override suspend fun exists(path: String): Boolean = delegate.exists(path)

    override suspend fun ensureDir(dir: String) = delegate.ensureDir(dir)

    override suspend fun listDir(dir: String): List<String> = delegate.listDir(dir)

    override suspend fun stat(path: String): FileStat? = delegate.stat(path)

    override fun openRead(path: String): ByteSource = delegate.openRead(path)

    override fun openWrite(path: String): ByteSink = delegate.openWrite(path)
}
