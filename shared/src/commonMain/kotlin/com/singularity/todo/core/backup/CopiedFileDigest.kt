package com.singularity.todo.core.backup

import com.singularity.todo.core.files.ByteSource
import com.singularity.todo.core.files.FileSystem
import okio.Buffer
import okio.HashingSink
import okio.blackholeSink

/**
 * The digest of the bytes that were copied into the archive for one file.
 *
 * The digest is of the bytes themselves and not of the file they came from:
 * it is computed as they are read, so it describes what the archive holds.
 */
internal data class CopiedFileDigest(val checksum: String, val sizeBytes: Long)

/**
 * A filesystem that says what it read.
 *
 * ## Why this exists
 *
 * The archive's attachment files are copied outside the read transaction, so
 * the bytes that end up in the archive are the bytes the file held *when it
 * was copied* — which is not necessarily the bytes the row describes. The row
 * was read in the snapshot; the file was read after it, and a file can be
 * rewritten in between.
 *
 * The check that the two agree needs the digest of the bytes that were
 * actually copied, and the only place that knows them is the copy itself.
 * So the copy is watched: this filesystem hashes every byte it hands out and
 * reports the digest when the file has been read to its end.
 *
 * Nothing else changes: the digest is computed from the bytes on their way to
 * the archive, so the file is read once and no attachment is ever held whole
 * in memory.
 *
 * A file that was not read to its end reports nothing — see [DigestingSource]
 * — and the export refuses an archive whose files were not all read.
 */
internal class DigestingFileSystem(
    private val delegate: FileSystem,
    private val onRead: (path: String, digest: CopiedFileDigest) -> Unit,
) : FileSystem by delegate {
    override fun openRead(path: String): ByteSource = DigestingSource(delegate.openRead(path), path, onRead)
}

/**
 * A source that hashes the bytes it hands out and reports them at its end.
 *
 * ## What it reports
 *
 * The digest is reported once, when the source has been read to its end: the
 * bytes that were handed out are all of the file's bytes, and their digest
 * is the digest of what went into the archive.
 *
 * ## What it does not report
 *
 * A source that is closed before its end was read has not delivered the
 * file, and no digest is reported for it: the digest of half a file is not
 * the digest of the file, and reporting it as one would make a copy that
 * failed look like a copy that passed. The failure that closed the source
 * is what the export reports — it travels out of the copy, and the archive
 * is not published.
 */
internal class DigestingSource(
    private val delegate: ByteSource,
    private val path: String,
    private val onRead: (String, CopiedFileDigest) -> Unit,
) : ByteSource {
    private val hashing = HashingSink.sha256(blackholeSink())
    private var size = 0L
    private var reported = false

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) {
            size += read
            val chunk = Buffer()
            chunk.write(buffer, offset, read)
            hashing.write(chunk, read.toLong())
        } else if (read < 0) {
            // The end of the file: the bytes that were copied are all of them,
            // and their digest is the digest of what went into the archive.
            report()
        }
        return read
    }

    override fun close() {
        delegate.close()
    }

    /**
     * The digest of the bytes that were read, reported once.
     *
     * The flag is set before the callback is called: a callback that throws
     * must not be called twice, and the failure it throws is the failure the
     * copy reports.
     */
    private fun report() {
        if (reported) return
        reported = true
        hashing.close()
        onRead(path, CopiedFileDigest(checksum = hashing.hash.hex(), sizeBytes = size))
    }
}
