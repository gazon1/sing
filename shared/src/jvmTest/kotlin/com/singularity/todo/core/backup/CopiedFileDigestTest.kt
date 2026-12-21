package com.singularity.todo.core.backup

import com.singularity.todo.core.files.ByteArraySource
import com.singularity.todo.core.files.ByteSource
import com.singularity.todo.core.files.JvmFileSystem
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The digest of the bytes that were copied into the archive.
 *
 * ## What is at stake
 *
 * The archive's attachment files are copied outside the read transaction, so
 * the bytes that end up in the archive are the bytes the file held *when it
 * was copied*. The row that describes the file was read earlier, and the
 * check that the two agree runs on the digest of the bytes that were copied.
 *
 * So the digest has to be the digest of the bytes that went into the archive,
 * it has to be reported when the file has been read whole, and it must not be
 * reported for a file that was not read whole — a digest of half a file is
 * not the digest of the file.
 */
@Tag("fast")
class CopiedFileDigestTest {
    /**
     * The digest is of the bytes the source handed out, however they came.
     */
    @Test
    fun `the digest is of the bytes the source handed out`() {
        val bytes = "the bytes of a file".toByteArray()
        val reports = mutableListOf<CopiedFileDigest>()
        val source = digesting(ChunkedSource(bytes, 3), reports)

        val read = readWhole(source)

        assertEquals(bytes.size.toLong(), read, "the source must hand out every byte")
        assertEquals(1, reports.size, "the digest must be reported once")
        assertEquals(BackupDomain.sha256Hex(bytes), reports.single().checksum)
        assertEquals(bytes.size.toLong(), reports.single().sizeBytes)
    }

    /**
     * The digest is reported once, and only at the end of the file.
     */
    @Test
    fun `the digest is reported once, at the end of the file`() {
        val bytes = "the bytes of a file".toByteArray()
        val reports = mutableListOf<CopiedFileDigest>()
        val source = digesting(ByteArraySource(bytes), reports)
        // The buffer holds the whole file, so the read that follows it is the
        // one that says the file has been read to its end.
        val buffer = ByteArray(64)

        source.read(buffer, 0, buffer.size)
        assertTrue(reports.isEmpty(), "the digest of a file that is not read yet is not the digest of the file")

        source.read(buffer, 0, buffer.size)
        assertEquals(1, reports.size, "the digest must be reported when the file has been read to its end")

        source.read(buffer, 0, buffer.size)
        assertEquals(1, reports.size, "the digest of a file must not be reported twice")
    }

    /**
     * A source that fails hands out no digest.
     *
     * The failure is what the export reports, and it travels out of the copy:
     * a digest of the bytes that were read before the failure would be a
     * digest of half a file.
     */
    @Test
    fun `a source that fails reports no digest`() {
        val reports = mutableListOf<CopiedFileDigest>()
        val source = digesting(FailingSource(), reports)

        assertFailsWith<IOException> { source.read(ByteArray(8), 0, 8) }
        assertTrue(reports.isEmpty(), "a file that was not read has no digest to report")
    }

    /**
     * A source that is closed before its end reports no digest.
     *
     * This is the limit of what the source can say: the bytes it handed out
     * are not all of the file's bytes, and the digest of half a file must not
     * be reported as the digest of the file.
     */
    @Test
    fun `a source that is closed before its end reports no digest`() {
        val reports = mutableListOf<CopiedFileDigest>()
        val source = digesting(ByteArraySource("the bytes of a file".toByteArray()), reports)

        source.close()

        assertTrue(reports.isEmpty(), "a file that was not read to its end has no digest to report")
    }

    /**
     * A callback that refuses is the refusal the copy reports.
     */
    @Test
    fun `a callback that throws is not swallowed`() {
        val bytes = "the bytes of a file".toByteArray()
        val source =
            DigestingSource(ByteArraySource(bytes), "file") { _, _ ->
                throw BackupPayloadError.InconsistentSnapshot(listOf("the file holds other bytes"))
            }
        val buffer = ByteArray(64)

        source.read(buffer, 0, buffer.size)
        assertFailsWith<BackupPayloadError.InconsistentSnapshot> { source.read(buffer, 0, buffer.size) }
    }

    /**
     * The filesystem hashes the bytes of the file it hands out.
     *
     * The file is a real one: the port is the project's, and the digest is
     * of the bytes that came out of it.
     */
    @Test
    fun `the filesystem hashes the bytes of the file it hands out`() {
        val bytes = "the bytes of a file".toByteArray()
        val file = File.createTempFile("copied-file-digest", ".dat")
        try {
            file.writeBytes(bytes)
            val reports = mutableListOf<CopiedFileDigest>()
            val fs = DigestingFileSystem(JvmFileSystem()) { _, digest -> reports += digest }

            val source = fs.openRead(file.absolutePath)
            val read = readWhole(source)
            source.close()

            assertEquals(bytes.size.toLong(), read)
            assertEquals(1, reports.size, "the digest must be reported once")
            assertEquals(BackupDomain.sha256Hex(bytes), reports.single().checksum)
            assertEquals(bytes.size.toLong(), reports.single().sizeBytes)
        } finally {
            file.delete()
        }
    }

    /** A source that hashes what it hands out and reports it. */
    private fun digesting(
        delegate: ByteSource,
        reports: MutableList<CopiedFileDigest>,
    ): DigestingSource = DigestingSource(delegate, "file") { _, digest -> reports += digest }

    /** Reads the source to its end, and says how many bytes it handed out. */
    private fun readWhole(source: ByteSource): Long {
        val buffer = ByteArray(8)
        var total = 0L
        while (true) {
            val read = source.read(buffer, 0, buffer.size)
            if (read < 0) break
            total += read
        }
        return total
    }
}

/** A source that hands out its bytes in pieces. */
private class ChunkedSource(private val bytes: ByteArray, private val maxChunk: Int) : ByteSource {
    private var position = 0

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= bytes.size) return -1
        val count = minOf(length, maxChunk, bytes.size - position)
        bytes.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun close() = Unit
}

/** A source whose read fails. */
private class FailingSource : ByteSource {
    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = throw IOException("the disk gave up")

    override fun close() = Unit
}
