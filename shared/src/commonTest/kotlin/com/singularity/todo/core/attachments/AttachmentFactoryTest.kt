package com.singularity.todo.core.attachments

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@Tag("fast")
class AttachmentFactoryTest {
    private val taskId = TaskId("t1")
    private val userId = UserId("u1")
    private val id = AttachmentId.fromString("att_1")
    private val now = Instant.fromEpochMilliseconds(1_700_000_000_000)

    @Test
    fun `the url attachment carries the url and the title it was given`() {
        val attachment =
            AttachmentFactory.url(
                taskId = taskId,
                userId = userId,
                id = id,
                url = "https://example.com/article",
                title = "Example Article",
                now = now,
            )

        assertEquals(AttachmentType.Url, attachment.type)
        assertEquals("https://example.com/article", attachment.url)
        assertEquals("Example Article", attachment.title)
        assertEquals(AttachmentSyncStatus.Pending, attachment.syncStatus)
        assertEquals(now, attachment.createdAt)
        assertEquals(now, attachment.updatedAt)
    }

    @Test
    fun `a url attachment with no title of its own shows its url`() {
        val attachment =
            AttachmentFactory.url(
                taskId = taskId,
                userId = userId,
                id = id,
                url = "https://example.com/article",
                title = null,
                now = now,
            )

        assertEquals("", attachment.title)
        assertEquals("https://example.com/article", attachment.displayTitle)
    }

    @Test
    fun `an image mime type makes an image attachment`() {
        assertEquals(AttachmentType.Image, AttachmentFactory.typeFor("image/png"))
        assertEquals(AttachmentType.File, AttachmentFactory.typeFor("application/pdf"))
        assertEquals(AttachmentType.File, AttachmentFactory.typeFor(null))

        val attachment =
            AttachmentFactory.file(
                taskId = taskId,
                userId = userId,
                id = id,
                file =
                    FileAttachmentSpec(
                        localPath = "/files/t1/att_1.png",
                        mimeType = "image/png",
                        fileSizeBytes = 12_345L,
                        checksum = "abc",
                    ),
                now = now,
            )

        assertEquals(AttachmentType.Image, attachment.type)
        assertTrue(attachment.isImage)
    }

    @Test
    fun `a row that was there keeps the moment it was made`() {
        val made = Instant.fromEpochMilliseconds(1_600_000_000_000)

        val attachment =
            AttachmentFactory.file(
                taskId = taskId,
                userId = userId,
                id = id,
                file =
                    FileAttachmentSpec(
                        localPath = "/files/t1/att_1.pdf",
                        mimeType = "application/pdf",
                        fileSizeBytes = 12_345L,
                        checksum = "abc",
                        title = "report.pdf",
                        createdAt = made,
                    ),
                now = now,
            )

        assertEquals(made, attachment.createdAt)
        assertEquals(now, attachment.updatedAt)
        assertEquals("report.pdf", attachment.title)
    }

    @Test
    fun `a row that says what kind it is keeps that kind`() {
        val attachment =
            AttachmentFactory.file(
                taskId = taskId,
                userId = userId,
                id = id,
                file =
                    FileAttachmentSpec(
                        localPath = "/files/t1/att_1.png",
                        mimeType = "image/png",
                        fileSizeBytes = 12_345L,
                        checksum = "abc",
                        type = AttachmentType.File,
                    ),
                now = now,
            )

        assertEquals(AttachmentType.File, attachment.type)
    }

    @Test
    fun `the same inputs give the same attachment`() {
        val first =
            AttachmentFactory.file(
                taskId = taskId,
                userId = userId,
                id = id,
                file =
                    FileAttachmentSpec(
                        localPath = "/files/t1/att_1.pdf",
                        mimeType = "application/pdf",
                        fileSizeBytes = 12_345L,
                        checksum = "abc",
                    ),
                now = now,
            )
        val second =
            AttachmentFactory.file(
                taskId = taskId,
                userId = userId,
                id = id,
                file =
                    FileAttachmentSpec(
                        localPath = "/files/t1/att_1.pdf",
                        mimeType = "application/pdf",
                        fileSizeBytes = 12_345L,
                        checksum = "abc",
                    ),
                now = now,
            )

        assertEquals(first, second)
    }
}
