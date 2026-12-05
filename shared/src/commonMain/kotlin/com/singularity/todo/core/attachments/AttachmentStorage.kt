package com.singularity.todo.core.attachments

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.ids.nextId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Stores attachment files on disk via the [FileSystem] port.
 *
 * Files are laid out at `$dir/$taskId/$id.$ext`. Directories are created
 * automatically on first write. Checksums use SHA-256.
 *
 * **Thread safety**: implementations must be safe for concurrent use from
 * multiple coroutines (all existing implementations are).
 */
class AttachmentStorage(private val fs: FileSystem, private val dir: String) {
    /**
     * Copies a file from `sourcePath` into attachment storage.
     * Returns the absolute local path on success.
     */
    suspend fun saveFile(
        taskId: String,
        id: String,
        sourcePath: String,
        ext: String,
    ): Result<String> =
        runCatchingCancellable {
            val target = AttachmentDomain.buildLocalPath(dir, taskId, id, ext)
            fs.ensureDir("$dir/$taskId")
            val source = fs.openRead(sourcePath)
            val sink = fs.openWrite(target)
            try {
                val buffer = ByteArray(8192)
                while (true) {
                    val read = source.read(buffer, 0, buffer.size)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                }
            } finally {
                source.close()
                sink.close()
            }
            target
        }

    /**
     * The path the attachment with these coordinates is stored at.
     *
     * The path is computed, not remembered: `saveBytes` computes it the same
     * way, so a caller that wants to know whether the file is already there
     * - before it writes one - asks here.
     */
    fun localPathFor(
        taskId: String,
        id: String,
        ext: String,
    ): String = AttachmentDomain.buildLocalPath(dir, taskId, id, ext)

    /**
     * The path a copy of an attachment file is kept at while a restore runs.
     *
     * A restore that writes over a file the account already has has to be able
     * to put the original back when the restore does not land, so the copy
     * needs a path of its own - a path under the attachment directory that
     * nothing points at, and that the restore removes when it is done with it.
     *
     * The copy belongs to one restore, and the path says so: [token] is the
     * name of the restore that took the copy. Two restores of the same
     * attachment keep their copies apart, because one restore taking away
     * the copy another one is about to put back is how an account loses a
     * file it still has.
     */
    fun restoreBackupPathFor(
        taskId: String,
        id: String,
        ext: String,
        token: String,
    ): String = AttachmentDomain.buildLocalPath("$dir/.restore", taskId, "$token-$id", ext)

    /**
     * Copies the file at [from] to [to], in pieces.
     *
     * The copy is streamed rather than read into memory: an attachment is a
     * photo or a document, and a restore that holds every attachment of an
     * account in memory twice is a restore that can fall over on a big
     * account.
     *
     * The bytes land in a file of their own first, and only a copy that
     * finished is moved over [to]. A file that was there before the copy is
     * therefore still there when the copy fails: a half written file never
     * takes the place of a file the account had.
     *
     * Returns `false` when there was nothing to copy.
     */
    suspend fun copyFile(
        from: String,
        to: String,
        log: Logger,
    ): Result<Boolean> {
        val scratch = "$to.part-${nextId()}"
        var landed = false
        try {
            val copied =
                runCatchingCancellable {
                    if (!fs.exists(from)) return@runCatchingCancellable false
                    val parent = to.substringBeforeLast('/', "")
                    if (parent.isNotEmpty()) fs.ensureDir(parent)
                    copyInPieces(from, scratch)
                    fs.move(scratch, to)
                    true
                }
            landed = copied.isSuccess
            return copied
        } finally {
            if (!landed) {
                discardPartialCopy(scratch, log)
            }
        }
    }

    /** The copy itself: the bytes of [from], written to [to] in pieces. */
    private fun copyInPieces(
        from: String,
        to: String,
    ) {
        val source = fs.openRead(from)
        val sink = fs.openWrite(to)
        try {
            val buffer = ByteArray(8192)
            while (true) {
                val read = source.read(buffer, 0, buffer.size)
                if (read < 0) break
                sink.write(buffer, 0, read)
            }
        } finally {
            source.close()
            sink.close()
        }
    }

    /**
     * Takes away the half file a failed copy left behind.
     *
     * A copy that fails halfway leaves half a file on the disk, and half a
     * file is not a file anybody can use - it is a fragment of the account
     * that nothing points at and nothing will clean up.
     *
     * Only the scratch file of the copy is taken away. The destination is
     * left alone: it is replaced by the move of a copy that finished, so
     * the file the account had is never the file the copy half wrote.
     *
     * A cleanup that fails is reported and not thrown: the copy has already
     * failed, and the failure of the copy is the one the caller has to see.
     */
    private suspend fun discardPartialCopy(
        path: String,
        log: Logger,
    ) {
        withContext(NonCancellable) {
            runCatchingCancellable {
                if (!fs.exists(path)) {
                    log.d { "The half file of the failed copy at $path was not there to take away" }
                    return@runCatchingCancellable
                }
                if (!fs.delete(path)) {
                    log.w { "The half file of the failed copy at $path could not be taken away" }
                }
            }.onFailure { error ->
                log.w(error) { "The half file of the failed copy at $path was not taken away" }
            }
        }
    }

    /**
     * Moves the file at [from] over the file at [to].
     *
     * The move is a rename, so the target is replaced in one step: a reader
     * never finds the file missing in between, and what is at [to] afterwards
     * is the whole of [from] and nothing else.
     */
    suspend fun moveFile(
        from: String,
        to: String,
    ): Result<Unit> = runCatchingCancellable { fs.move(from, to) }

    /** Returns the size in bytes of the file at [path], or 0 if it does not exist. */
    suspend fun fileSize(path: String): Long = fs.stat(path)?.sizeBytes ?: 0L

    /**
     * Saves raw bytes directly into attachment storage.
     * Returns the absolute local path on success.
     */
    suspend fun saveBytes(
        taskId: String,
        id: String,
        data: ByteArray,
        ext: String,
    ): Result<String> =
        runCatchingCancellable {
            val target = AttachmentDomain.buildLocalPath(dir, taskId, id, ext)
            fs.ensureDir("$dir/$taskId")
            fs.writeBytes(target, data)
            target
        }

    /**
     * Computes SHA-256 checksum of the file at `localPath`.
     * Used for deduplication and integrity verification.
     */
    suspend fun computeChecksum(localPath: String): Result<String> =
        runCatchingCancellable {
            val source = fs.openRead(localPath)
            val hashingSink = okio.HashingSink.sha256(okio.blackholeSink())
            try {
                val buffer = ByteArray(8192)
                while (true) {
                    val read = source.read(buffer, 0, buffer.size)
                    if (read < 0) break
                    val okioBuffer = okio.Buffer()
                    okioBuffer.write(buffer, 0, read)
                    hashingSink.write(okioBuffer, read.toLong())
                }
            } finally {
                source.close()
                hashingSink.close()
            }
            hashingSink.hash.hex()
        }

    /** Deletes the file at `path`. Returns `true` if the file existed. */
    suspend fun deleteFile(path: String): Result<Boolean> =
        runCatchingCancellable {
            fs.delete(path)
        }

    /** Returns `true` if a file exists at `path`. */
    suspend fun fileExists(path: String): Boolean = fs.exists(path)
}
