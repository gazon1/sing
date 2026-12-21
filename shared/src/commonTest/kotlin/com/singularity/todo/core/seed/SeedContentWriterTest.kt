package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.attachments.annotation.TextRange
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The content a seeded task carries around its own fields.
 *
 * A backup round trip is only a round trip if the *whole* profile comes back:
 * the tags a task is filed under, the steps of its checklist, the file attached
 * to it and the note written against that file are rows of their own, and the
 * archive carries every one of them. These tests hold the seed's side of that:
 * the content is written where the backup reads it from.
 *
 * Tag: `@Tag("fast")` — fakes and an in-memory file system, so it can never
 * outlive a second.
 */
@Tag("fast")
class SeedContentWriterTest {
    private val currentUser = FakeProfileAwareCurrentUser()
    private val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
    private val notes: NotesRepository = FakeNotesRepository(currentUser = currentUser)
    private val projects: ProjectsRepository = FakeProjectsRepository(currentUser = currentUser)
    private val tags = FakeTagsRepository(currentUser = currentUser)
    private val checklist = FakeChecklistRepository()
    private val attachments = FakeAttachmentRepository(currentUser = currentUser)

    /** The files the seed has written — the map the file system writes into. */
    private val writtenFiles = mutableMapOf<String, ByteArray>()
    private val files = MapFileSystem(writtenFiles)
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

    @Test
    fun `a tag the profile does not have yet is created and the task is filed under it`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            content.writeTags(taskId, listOf("Backup"))

            val tag = tags.observeAll().first().single()
            assertEquals("Backup", tag.name)
            assertEquals(listOf(tag.id), tasks.getTagIds(taskId).first())
        }

    @Test
    fun `a tag the profile already has is used, not duplicated`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            content.writeTags(taskId, listOf("Backup"))
            content.writeTags(taskId, listOf("Backup"))

            assertEquals(1, tags.observeAll().first().size)
        }

    @Test
    fun `the checklist steps are the ones the seed named`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            content.writeChecklistItems(taskId, listOf("First step", "Second step"))

            val titles = checklist.watchByTask(taskId.value).first().map { it.title }
            assertEquals(listOf("First step", "Second step"), titles)
        }

    @Test
    fun `the attachment is a row and a file, and the row carries the bytes' checksum`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\nsecond line\n")

            val attachment = attachments.get(id)
            assertNotNull(attachment)
            assertEquals("notes.txt", attachment.title)
            val path = assertNotNull(attachment.localPath)
            assertEquals(
                "first line\nsecond line\n".encodeToByteArray().decodeToString(),
                files.readBytes(path).decodeToString(),
            )
            assertEquals(storage.computeChecksum(path).getOrThrow(), attachment.checksum)
        }

    @Test
    fun `the annotation is written against the attachment, anchored at the quote`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\nsecond line\n")

            content.writeAnnotation(id, quote = "first line", note = "a note about it")

            val annotation = annotations.watchForAttachment(id).first().single()
            assertEquals("a note about it", annotation.note)
            assertEquals("first line", annotation.range.quote)
        }

    @Test
    fun `a step the task already carries is not written a second time`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            content.writeChecklistItems(taskId, listOf("First step"))
            content.writeChecklistItems(taskId, listOf("First step"))

            val titles = checklist.watchByTask(taskId.value).first().map { it.title }
            assertEquals(listOf("First step"), titles)
        }

    @Test
    fun `the file the task already has under that name is written again, not a second file`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val first = content.writeTextAttachment(taskId, "notes.txt", "first line\n")
            val second = content.writeTextAttachment(taskId, "notes.txt", "second line\n")

            assertEquals(first, second)
            assertEquals(1, attachments.watchByTask(taskId).first().size)
            val path = assertNotNull(attachments.get(second)?.localPath)
            assertEquals("second line\n", files.readBytes(path).decodeToString())
        }

    /**
     * A row that does not hold a file is not the file the seed writes over.
     *
     * A link to a page can carry the name of a file, and the seed writes a
     * file under that name. The row of the link is not the row of the file:
     * the link the account had is left alone, and the file arrives as a row
     * of its own.
     */
    @Test
    fun `a URL the account had is left alone, and the file arrives as a row of its own`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val urlId = AttachmentId.generate()
            attachments.seed(
                Attachment(
                    id = urlId,
                    taskId = taskId,
                    userId = currentUser.scopedUserId.value,
                    type = AttachmentType.Url,
                    url = "https://example.com/notes.txt",
                    title = "notes.txt",
                    createdAt = stamp,
                    updatedAt = stamp,
                ),
            )

            val id = content.writeTextAttachment(taskId, "notes.txt", "the fixture's bytes\n")

            val link = assertNotNull(attachments.get(urlId), "the link the account had is still there")
            assertEquals(AttachmentType.Url, link.type, "the row is still the link it was")
            assertEquals("https://example.com/notes.txt", link.url, "the link is the one the account had")
            assertNotEquals(urlId, id, "the seed wrote a row of its own")
            val file = assertNotNull(attachments.get(id), "the file the seed wrote is there")
            assertEquals(AttachmentType.File, file.type, "the row the seed wrote holds a file")
            assertEquals(
                2,
                attachments.watchByTask(taskId).first().size,
                "the link and the file are two rows",
            )
        }

    @Test
    fun `a note the file already carries is not written twice`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\nsecond line\n")

            content.writeAnnotation(id, quote = "first line", note = "a note about it")
            content.writeAnnotation(id, quote = "first line", note = "a note about it")

            assertEquals(1, annotations.watchForAttachment(id).first().size)
        }

    @Test
    fun `a row that cannot be written leaves no file behind`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            attachments.createOverride = Result.failure(IllegalStateException("the row could not be written"))

            assertFailsWith<IllegalStateException> {
                content.writeTextAttachment(taskId, "notes.txt", "first line\n")
            }

            assertEquals(
                emptyList(),
                writtenFiles.keys.toList(),
                "a file no row points at is a file the profile grows on every failed seed",
            )
        }

    @Test
    fun `a file that was there before is not taken away when the row cannot be written`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\n")
            val path = assertNotNull(attachments.get(id)?.localPath)
            attachments.createOverride = Result.failure(IllegalStateException("the row could not be written"))

            assertFailsWith<IllegalStateException> {
                content.writeTextAttachment(taskId, "notes.txt", "second line\n")
            }

            assertEquals(
                true,
                writtenFiles.containsKey(path),
                "the file the account had is not taken away by a write that failed",
            )
        }

    /**
     * The file the row pointed at and that the seed did not write over is taken
     * away with the write.
     *
     * A row can point at a file the seed is not going to write over — the file
     * was written under another name — and then the write leaves that file
     * behind with nothing pointing at it: a file the profile grows on every
     * seed and nothing ever removes.
     */
    @Test
    fun `the file the row pointed at and that the seed did not write over is taken away`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val oldPath = "/attachments/elsewhere/old.txt"
            files.writeBytes(oldPath, "the account's bytes\n".encodeToByteArray())
            attachments.seed(
                Attachment(
                    id = AttachmentId.generate(),
                    taskId = taskId,
                    userId = currentUser.scopedUserId.value,
                    type = AttachmentType.File,
                    title = "notes.txt",
                    localPath = oldPath,
                    fileSizeBytes = 18L,
                    mimeType = "text/plain",
                    checksum = "",
                    createdAt = stamp,
                    updatedAt = stamp,
                ),
            )

            content.writeTextAttachment(taskId, "notes.txt", "the fixture's bytes\n")

            assertEquals(
                false,
                writtenFiles.containsKey(oldPath),
                "the file nothing points at any more is litter",
            )
            val row = assertNotNull(attachments.observeAll().first().single())
            assertNotEquals(oldPath, row.localPath, "the row points at the file the seed wrote")
        }

    @Test
    fun `the MIME type of a seeded file is the one the app knows the name by`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val id = content.writeTextAttachment(taskId, "rows.csv", "a,b\n")

            assertEquals("text/csv", attachments.get(id)?.mimeType)
        }

    @Test
    fun `the MIME type of a seeded text file is text`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\n")

            assertEquals("text/plain", attachments.get(id)?.mimeType)
        }

    @Test
    fun `a name the app does not know is a text file`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val id = content.writeTextAttachment(taskId, "notes.md", "first line\n")

            assertEquals("text/plain", attachments.get(id)?.mimeType)
        }

    /**
     * The seed writes text, so a name the app reads as an image or as a
     * document is refused — before the file and before the row.
     *
     * A text file under such a name is a fixture the app cannot open: the
     * row says the file is a picture, and the picture is a sentence.
     */
    @Test
    fun `a name the app reads as an image or as a document is refused before anything is written`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            listOf("picture.png", "document.pdf").forEach { name ->
                assertFailsWith<IllegalArgumentException>("'$name' is refused") {
                    content.writeTextAttachment(taskId, name, "first line\n")
                }
            }

            assertEquals(emptyList(), attachments.watchByTask(taskId).first(), "no row was written")
            assertEquals(emptyList(), writtenFiles.keys.toList(), "no file was written")
        }

    @Test
    fun `a failed overwrite puts the bytes the account had back`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\n")
            val row = assertNotNull(attachments.get(id))
            val path = assertNotNull(row.localPath)
            attachments.createOverride = Result.failure(IllegalStateException("the row could not be written"))

            assertFailsWith<IllegalStateException> {
                content.writeTextAttachment(taskId, "notes.txt", "second line\n")
            }

            assertEquals(
                "first line\n",
                files.readBytes(path).decodeToString(),
                "the file the account had is put back the way it was",
            )
            assertEquals(
                row.checksum,
                storage.computeChecksum(path).getOrThrow(),
                "the row and the file it points at agree about the bytes",
            )
            assertEquals(
                emptyList(),
                writtenFiles.keys.filter { it.contains(".scratch") },
                "the copy the write kept of the file is taken away when the write lands or fails",
            )
        }

    @Test
    fun `the row that was there keeps the moment it was made and gets a new one when its content is replaced`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\n")
            val first = assertNotNull(attachments.get(id))

            // A moment of real time passes, so the two writes cannot land on the
            // same instant of the clock.
            withContext(Dispatchers.Default) { delay(5) }
            content.writeTextAttachment(taskId, "notes.txt", "second line\n")

            val second = assertNotNull(attachments.get(id))
            assertEquals(first.createdAt, second.createdAt, "the row did not become a new row")
            assertTrue(second.updatedAt > first.updatedAt, "the content was replaced, and that is a change")
        }

    @Test
    fun `the row carries the size and the checksum of the bytes that are on the disk`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            val id = content.writeTextAttachment(taskId, "notes.txt", "four\nlines\n")

            val row = assertNotNull(attachments.get(id))
            val path = assertNotNull(row.localPath)
            assertEquals(files.readBytes(path).size.toLong(), row.fileSizeBytes)
            assertEquals(storage.computeChecksum(path).getOrThrow(), row.checksum)
        }

    @Test
    fun `a tag this seed made is taken back when the task cannot be filed under it`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            content.writeTags(taskId, listOf("Kept"))
            tasks.addTagsOverride = Result.failure(IllegalStateException("the link could not be written"))

            assertFailsWith<IllegalStateException> {
                content.writeTags(taskId, listOf("Fresh"))
            }

            val live =
                tags
                    .observeAll()
                    .first()
                    .filter { it.deletedAt == null }
                    .map { it.name }
            assertEquals(
                listOf("Kept"),
                live,
                "the seed takes back the tag it made, and leaves the one the account had",
            )
        }

    @Test
    fun `a step this seed made is taken back when a later step cannot be written`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            content.writeChecklistItems(taskId, listOf("Kept step"))
            checklist.addItemOverride = { title ->
                if (title ==
                    "Second step"
                ) {
                    Result.failure(IllegalStateException("the step could not be written"))
                } else {
                    null
                }
            }

            assertFailsWith<IllegalStateException> {
                content.writeChecklistItems(taskId, listOf("First step", "Second step"))
            }

            val titles = checklist.watchByTask(taskId.value).first().map { it.title }
            assertEquals(
                listOf("Kept step"),
                titles,
                "the seed takes back the step it made, and leaves the one the task had",
            )
        }

    @Test
    fun `the task is filed under a tag once, however many times the seed runs`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            content.writeTags(taskId, listOf("Backup"))
            content.writeTags(taskId, listOf("Backup"))

            assertEquals(1, tasks.getTagIds(taskId).first().size)
        }

    /**
     * A note is identified by its text and by the span it points at.
     *
     * The production model keeps two notes of the same text at two different
     * anchors, and the seed's note is anchored at the file's first line — so
     * the note the account wrote at another anchor does not stand in for the
     * note the seed asks for, and the seed writes its own.
     */
    @Test
    fun `a note with the same text at another anchor does not stop the note the seed writes`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\nsecond line\n")
            // A note the account wrote itself: the same text, at another anchor.
            annotations
                .create(
                    TextRange(attachmentId = id, start = 11, end = 21, quote = "second line"),
                    "a note about it",
                ).getOrThrow()

            content.writeAnnotation(id, quote = "first line", note = "a note about it")

            val notes = annotations.watchForAttachment(id).first()
            assertEquals(
                2,
                notes.size,
                "a note is identified by its text and its anchor, so the note the seed writes is a note of its own",
            )
            val seedNote = notes.single { it.range.quote == "first line" }
            assertEquals("a note about it", seedNote.note, "the note the seed wrote says what it was asked to say")
            assertEquals(0, seedNote.range.start, "the note the seed wrote is anchored at the file's first line")
            assertEquals(
                11,
                notes.single { it.range.quote == "second line" }.range.start,
                "the note the account wrote is left alone",
            )
        }

    /**
     * The take-back of the note the seed made leaves the note the account
     * wrote alone.
     *
     * The two notes say the same thing and point at different places, so the
     * take-back finds the one the seed wrote by the anchor as well as by the
     * text — a take-back that went by the text alone would take the account's
     * note away with the seed's.
     */
    @Test
    fun `a note the seed made is taken back, and the note the account wrote is left alone`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\nsecond line\n")
            // The note the account wrote: the same text, at another anchor.
            annotations
                .create(
                    TextRange(attachmentId = id, start = 11, end = 21, quote = "second line"),
                    "a note about it",
                ).getOrThrow()
            // The write of the seed's own note is cut short after the row was committed.
            annotations.afterCreate = { throw CancellationException("the seed was cut short") }

            assertFailsWith<CancellationException> {
                content.writeAnnotation(id, quote = "first line", note = "a note about it")
            }

            val notes = annotations.watchForAttachment(id).first()
            assertEquals(1, notes.size, "the note the seed made is taken back")
            assertEquals(11, notes.single().range.start, "the note the account wrote is left alone")
        }

    @Test
    fun `the file the task already has is written again, and the row says what the file holds`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id
            val id = content.writeTextAttachment(taskId, "notes.txt", "first line\n")

            content.writeTextAttachment(taskId, "notes.txt", "second line\n")

            val row = assertNotNull(attachments.get(id))
            val path = assertNotNull(row.localPath)
            assertEquals("second line\n", files.readBytes(path).decodeToString())
            assertEquals(storage.computeChecksum(path).getOrThrow(), row.checksum)
        }

    /**
     * A content that cannot be written as asked writes nothing at all.
     *
     * The quote of a note is the text the note points at: a quote the file
     * does not hold is a note that resolves to nothing the moment it is
     * written. The content is checked before the first write, so the tag, the
     * step and the file of such a fixture are never written.
     */
    @Test
    fun `a quote that is not the text of the file is refused before anything is written`() =
        runTest {
            val taskId = writer.writeTask(TaskSeed(title = "BackupTask", stamp = stamp)).id

            assertFailsWith<IllegalArgumentException> {
                content.writeContent(
                    taskId,
                    SeedContentSpec(
                        tags = listOf("Fresh"),
                        checklist = listOf("Fresh step"),
                        attachment =
                            SeedAttachmentSpec(
                                fileName = "notes.txt",
                                content = "notes.txt\nSeeded attachment content.\n",
                            ),
                        annotation =
                            SeedAnnotationSpec(
                                quote = "a line the file does not hold",
                                note = "a note about it",
                            ),
                    ),
                )
            }

            assertEquals(emptyList(), tags.observeAll().first().map { it.name }, "no tag was written")
            assertEquals(emptyList(), checklist.watchByTask(taskId.value).first(), "no step was written")
            assertEquals(emptyList(), attachments.watchByTask(taskId).first(), "no row was written")
            assertEquals(emptyList(), writtenFiles.keys.toList(), "no file was written")
        }
}
