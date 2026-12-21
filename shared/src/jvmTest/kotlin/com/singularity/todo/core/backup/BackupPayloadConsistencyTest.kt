package com.singularity.todo.core.backup

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the export can prove about the bytes of an attachment.
 *
 * ## What is at stake
 *
 * The rows of an attachment are read in the snapshot and its file is copied
 * after it, so the bytes that go into the archive are the bytes the file held
 * when it was copied. The check that the two agree is what keeps the archive
 * from carrying a row and a file that disagree.
 *
 * A checksum proves the identity of the bytes. A size says how many bytes
 * there are, and says nothing about which ones they are — and the check must
 * not pretend otherwise.
 */
@Tag("fast")
class BackupPayloadConsistencyTest {
    /**
     * A checksum that matches is what the row described.
     */
    @Test
    fun `a checksum that matches is no problem`() {
        val bytes = "the bytes of a file".toByteArray()
        val checksum = BackupDomain.sha256Hex(bytes)

        val problem =
            BackupPayloadConsistency.attachmentProblem(
                AttachmentBytesExpectation("att-1", checksum, bytes.size.toLong()),
                CopiedFileDigest(checksum = checksum, sizeBytes = bytes.size.toLong()),
            )

        assertNull(problem, "the bytes the row describes are not a problem")
    }

    /**
     * A checksum that does not match is a problem, and it names the file.
     */
    @Test
    fun `a checksum that does not match is a problem`() {
        val bytes = "the bytes of a file".toByteArray()
        val other = "the bytes of another file".toByteArray()

        val problem =
            BackupPayloadConsistency.attachmentProblem(
                AttachmentBytesExpectation("att-1", BackupDomain.sha256Hex(bytes), bytes.size.toLong()),
                CopiedFileDigest(checksum = BackupDomain.sha256Hex(other), sizeBytes = other.size.toLong()),
            )

        assertNotNull(problem, "bytes that are not the bytes the row describes are a problem")
        assertTrue(problem.contains("att-1"), "the problem must name the attachment: $problem")
    }

    /**
     * Without a checksum, a size that does not match is a problem.
     *
     * The row says how many bytes its file has, and the file has another
     * number of them: it is not the file the row describes.
     */
    @Test
    fun `without a checksum a size that does not match is a problem`() {
        val problem =
            BackupPayloadConsistency.attachmentProblem(
                AttachmentBytesExpectation("att-1", checksum = null, sizeBytes = 10L),
                CopiedFileDigest(checksum = BackupDomain.sha256Hex("other bytes".toByteArray()), sizeBytes = 11L),
            )

        assertNotNull(problem, "a file of another size is not the file the row describes")
        assertTrue(problem.contains("att-1"), "the problem must name the attachment: $problem")
    }

    /**
     * Without a checksum, a size that matches is no problem — and the bytes
     * are not compared.
     *
     * This is the limit of the check, written down: without a checksum the
     * size is all the row says, and a file that was rewritten with bytes of
     * the same length passes. The check does not claim more than it proves.
     */
    @Test
    fun `without a checksum a size that matches says nothing about the bytes`() {
        val problem =
            BackupPayloadConsistency.attachmentProblem(
                AttachmentBytesExpectation("att-1", checksum = null, sizeBytes = 10L),
                CopiedFileDigest(checksum = BackupDomain.sha256Hex("other bytes".toByteArray()), sizeBytes = 10L),
            )

        assertNull(problem, "the size is what the row says, and the size is not a claim about the content")
    }

    /**
     * A row that says nothing about its bytes expects nothing of its file.
     */
    @Test
    fun `a row that says nothing about its bytes expects nothing of it`() {
        val problem =
            BackupPayloadConsistency.attachmentProblem(
                AttachmentBytesExpectation("att-1", checksum = null, sizeBytes = null),
                CopiedFileDigest(checksum = BackupDomain.sha256Hex("other bytes".toByteArray()), sizeBytes = 10L),
            )

        assertNull(problem, "there is nothing to compare the bytes with")
    }

    /**
     * The rows that name a file are the rows that expect something of it.
     */
    @Test
    fun `the expectations of a payload are the rows that name a file`() {
        val payload =
            BackupPayload(
                schemaVersion = BackupFormat.json_schema_version,
                attachments =
                    listOf(
                        AttachmentDto(
                            id = "att-1",
                            taskId = "task-1",
                            type = "File",
                            localPath = "/files/one.dat",
                            fileSizeBytes = 10L,
                            checksum = "abc",
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                        AttachmentDto(
                            id = "att-2",
                            taskId = "task-1",
                            type = "File",
                            localPath = "/files/two.dat",
                            createdAt = 1L,
                            updatedAt = 1L,
                        ),
                    ),
            )

        val expectations = BackupPayloadConsistency.attachmentExpectations(payload)

        assertEquals(setOf("/files/one.dat", "/files/two.dat"), expectations.keys)
        assertEquals("abc", expectations.getValue("/files/one.dat").single().checksum)
        assertEquals(10L, expectations.getValue("/files/one.dat").single().sizeBytes)
        assertNull(
            expectations.getValue("/files/two.dat").single().checksum,
            "a row without a checksum expects nothing of the content",
        )
        assertNull(
            expectations.getValue("/files/two.dat").single().sizeBytes,
            "a row without a size expects nothing of the content",
        )
    }
}
