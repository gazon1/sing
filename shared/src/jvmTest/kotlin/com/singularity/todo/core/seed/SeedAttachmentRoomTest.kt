package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.attachments.AttachmentId
import com.singularity.todo.core.attachments.AttachmentRepository
import com.singularity.todo.core.attachments.AttachmentRepositoryImpl
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.attachments.AttachmentType
import com.singularity.todo.core.attachments.StubAttachmentUploadService
import com.singularity.todo.core.database.DatabaseTestFixture
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.test.fakes.FakeAttachmentAnnotationRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The take-back of an attachment, against the storage that really holds it.
 *
 * ## What these tests are about
 *
 * The seed tells the row it wrote from the moment the row carries, from the
 * path of the file and from the checksum of its bytes. Two of the three
 * survive the way the row is stored; the moment does not — the row is written
 * in milliseconds, and the seed wrote a moment finer than that.
 *
 * A fake repository cannot show this: it keeps the moment it was given, so
 * the comparison the take-back makes always holds. The database keeps the
 * moment the row was stored as, and the comparison has to be made in the
 * precision the database keeps it in.
 *
 * So the repository under the seed here is the real one, over a real Room
 * database, and the file under it is a real file on the disk.
 *
 * ## The moment of the test
 *
 * The cancellation arrives *after* the row was committed: the row is in the
 * database, and the result of the write never came. That is the moment the
 * take-back exists for — the caller never learns which row it wrote, so the
 * take-back has to recognise the row from what is in it.
 */
@Tag("fast")
class SeedAttachmentRoomTest {
    @field:AutoClose
    private val fixture = DatabaseTestFixture.onDisk()

    private val currentUser = FakeProfileAwareCurrentUser()
    private val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
    private val tags = FakeTagsRepository(currentUser = currentUser)
    private val checklist = FakeChecklistRepository()
    private val annotations = FakeAttachmentAnnotationRepository(currentUser = currentUser)

    /** The directory the attachments live in — the fixture's own, so it goes with it. */
    private val attachmentDir: String get() = File(fixture.directory(), "attachments").absolutePath

    private val storage = AttachmentStorage(JvmFileSystem(), attachmentDir)

    /** The repository the seed really writes through: Room, and no other story. */
    private val attachments: AttachmentRepository =
        AttachmentRepositoryImpl(
            dao = fixture.database().attachmentDao(),
            storage = storage,
            uploadService = StubAttachmentUploadService(),
            clock = Clock.System,
            currentUser = currentUser,
        )

    private val taskId = TaskId("task-1")

    /** The content a link names: a file, and nothing else. */
    private fun spec(
        fileName: String = "notes.txt",
        content: String = "$fileName\nSeeded attachment content.\n",
    ): SeedContentSpec = SeedContentSpec(attachment = SeedAttachmentSpec(fileName = fileName, content = content))

    /**
     * The seed, writing through the repository it is given.
     *
     * The repository under the seed is the real one, and the cancellation is
     * raised on top of it: the row really is in the database, and the seed
     * never learns that it wrote it.
     */
    private fun contentThrough(repository: AttachmentRepository): SeedContentWriter =
        SeedContentWriter(
            tasks = tasks,
            tags = tags,
            checklist = checklist,
            attachments = repository,
            storage = storage,
            annotations = annotations,
            currentUser = currentUser,
        )

    @Test
    fun `a row the seed wrote and then lost the result of is taken back`() =
        runTest {
            val writer = contentThrough(CutShortAfterCommit(attachments))

            assertFailsWith<CancellationException> {
                writer.writeContent(taskId, spec())
            }

            assertNull(
                attachments.watchByTask(taskId).first().firstOrNull(),
                "the row the seed wrote is taken back — the profile holds no row that no run of the fixture wrote",
            )
            assertTrue(
                File(attachmentDir).walkTopDown().filter { it.isFile }.none { it.name == "notes.txt" },
                "the file the seed wrote is taken away — a file no row points at is litter",
            )
        }

    @Test
    fun `a row the account had is put back the way the account had it`() =
        runTest {
            // What the account had before the seed ran: a file of its own, under
            // the name the seed writes over.
            val accountBytes = "notes.txt\nThe account's own bytes.\n"
            val id = AttachmentId.generate()
            val path =
                storage
                    .saveBytes(taskId.value, id.value, accountBytes.encodeToByteArray(), "txt")
                    .getOrThrow()
            val accountRow =
                Attachment(
                    id = id,
                    taskId = taskId,
                    userId = currentUser.current,
                    type = AttachmentType.File,
                    title = "notes.txt",
                    localPath = path,
                    fileSizeBytes = accountBytes.length.toLong(),
                    mimeType = "text/plain",
                    checksum = storage.computeChecksum(path).getOrThrow(),
                    createdAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                    updatedAt = Instant.fromEpochMilliseconds(1_700_000_000_000L),
                )
            attachments.create(accountRow).getOrThrow()

            val writer = contentThrough(CutShortAfterCommit(attachments))

            assertFailsWith<CancellationException> {
                writer.writeContent(taskId, spec())
            }

            val row = assertNotNull(attachments.get(id), "the row the account had is still there")
            assertEquals(accountRow.checksum, row.checksum, "the row says what the file holds")
            assertEquals(accountRow.createdAt, row.createdAt, "the row did not become a new row")
            assertEquals(
                accountRow.updatedAt,
                row.updatedAt,
                "the content was put back, and that is not a change of the row",
            )
            assertEquals(
                accountBytes,
                File(path).readText(),
                "the file the account had is the file that is there",
            )
        }
}

/**
 * The repository the seed writes through, with the cancellation the seed cannot see.
 *
 * The row is written and committed, and the result never arrives: the seed is
 * cut short *after* the database has committed. Everything underneath is the
 * real repository over a real database — the row really is in Room, and it
 * really comes back with the precision Room keeps it in.
 *
 * Only the seed's own write is cut short: the take-back writes through the
 * same repository, and a take-back that was cut short too would never finish.
 */
private class CutShortAfterCommit(private val delegate: AttachmentRepository) : AttachmentRepository by delegate {
    /** Whether the seed's own write has already been cut short. */
    private var cutShort = false

    override suspend fun create(attachment: Attachment): Result<Attachment> {
        val written = delegate.create(attachment)
        return cutShortUnlessTakeBack(written)
    }

    override suspend fun createAssumingPathLock(attachment: Attachment): Result<Attachment> {
        val written = delegate.createAssumingPathLock(attachment)
        return cutShortUnlessTakeBack(written)
    }

    private fun cutShortUnlessTakeBack(written: Result<Attachment>): Result<Attachment> {
        if (!cutShort) {
            cutShort = true
            throw CancellationException("the seed was cut short after the row was committed")
        }
        return written
    }
}
