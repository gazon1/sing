package com.singularity.todo.core.backup

import com.singularity.todo.core.files.ByteSink
import com.singularity.todo.core.files.ByteSource
import com.singularity.todo.core.files.FileStat
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException

/**
 * A filesystem with a document provider beside it.
 *
 * ## What it is for
 *
 * The export publishes to a `content://` document in two steps: the archive is
 * staged in the app's own storage, and only then copied into the document.
 * What that buys is a promise about *what the document holds* and *when*, and
 * a fake that only answers "did it fail" cannot say either.
 *
 * So this fake keeps the documents' bytes, records what happened in order,
 * and can be told to fail: the staging write, the copy into the document, or
 * the deletion of a document the provider does not let go of.
 *
 * ## What it does not fake
 *
 * The staged archive is a real file on the real disk: the local half of this
 * fake is the delegate's, so the archive that is published is a real archive,
 * and a test can import it.
 */
class FakeSafFileSystem(private val delegate: FileSystem = JvmFileSystem()) : FileSystem {
    private val documents = LinkedHashMap<String, ByteArray>()
    private val names = mutableMapOf<String, Int>()

    /** What happened, in order: `open-write:<path>`, `close-write:<path>`, and so on. */
    val events = mutableListOf<String>()

    /** The documents whose deletion was attempted. */
    val deleteAttempts = mutableListOf<String>()

    /** The size of every write into a document, in order. */
    val documentWrites = mutableListOf<Int>()

    /** The bytes of every local file that was written, by path. */
    val writtenFiles = mutableMapOf<String, ByteArray>()

    /**
     * Called after every write into a document, with the bytes in it.
     *
     * This is the hook a test uses to act *while* the copy is running — to
     * cancel it, for instance, between two chunks.
     */
    var onDocumentWrite: ((Int) -> Unit)? = null

    /**
     * How many bytes a read from a local file yields at a time.
     *
     * The copy of the staged archive reads the file in chunks of the codec's
     * buffer, and a small archive is copied in one write. A test that has to
     * cancel *between* two chunks needs an archive that is copied in several,
     * and this makes every read short.
     */
    var localReadChunkBytes: Int? = null

    /** Fails the next local write — the write of the staged archive. */
    var failNextLocalWrite: Boolean = false

    /** Fails the copy into a document once this many bytes are in it. */
    var failDocumentWriteAfterBytes: Int? = null

    /**
     * Whether the provider refuses to open the document for writing.
     *
     * A document the export never opened is not one it wrote into, and a
     * document it did not touch is not its to delete.
     */
    var failDocumentOpen: Boolean = false

    /**
     * Whether the provider reports the size of a document.
     *
     * A provider that does not report a size answers 0 for a document it
     * knows nothing about — and 0 is what an empty document answers too.
     */
    var reportDocumentSize: Boolean = true

    /** Whether the provider lets a document be deleted. */
    var documentDeletionSupported: Boolean = true

    /**
     * Whether the provider fails when the document's stream is closed.
     *
     * The close is what makes the bytes real: the last piece of the archive
     * is still in the provider's buffer until the stream is closed. A close
     * that fails means the document may hold a truncated archive, and the
     * export must fail rather than report a success that is not there.
     */
    var failDocumentClose: Boolean = false

    /**
     * The document the create-document flow would make.
     *
     * A name that is taken becomes another document rather than a
     * replacement: the provider owns the name, and a new document is what a
     * second save under the same name gets.
     */
    fun newDocument(displayName: String): String {
        val version = (names[displayName] ?: 0) + 1
        names[displayName] = version
        val uri = "content://provider/document/$version:$displayName"
        documents[uri] = ByteArray(0)
        return uri
    }

    /** The bytes the document holds. */
    fun bytesOf(uri: String): ByteArray = documents[uri] ?: error("no document: $uri")

    /** Whether the document is there at all. */
    fun has(uri: String): Boolean = uri in documents

    /** The bytes of the file that was written to [path]. */
    fun bytesWrittenTo(path: String): ByteArray = writtenFiles[path] ?: error("nothing was written to $path")

    /** The single local file that was written — the staged archive. */
    fun stagedArchive(): ByteArray = writtenFiles.values.single()

    override suspend fun readBytes(path: String): ByteArray =
        if (isDocument(path)) {
            documents[path] ?: throw FileNotFoundException(path)
        } else {
            delegate.readBytes(path)
        }

    override suspend fun writeBytes(
        path: String,
        data: ByteArray,
    ) {
        if (isDocument(path)) {
            documents[path] = data
        } else {
            delegate.writeBytes(path, data)
        }
    }

    override suspend fun move(
        from: String,
        to: String,
    ) = delegate.move(from, to)

    /**
     * The deletion, which is the provider's decision when the path is a document.
     *
     * A provider that does not let a document go refuses the deletion, and
     * the refusal is a failure: the export does not promise a cleanup the
     * provider does not support, and the failure that made the export fail is
     * not replaced by the failure of the cleanup.
     */
    override suspend fun delete(path: String): Boolean {
        if (!isDocument(path)) return delegate.delete(path)
        deleteAttempts += path
        if (!documentDeletionSupported) throw IOException("the provider refuses to delete the document")
        return documents.remove(path) != null
    }

    override suspend fun exists(path: String): Boolean =
        if (isDocument(path)) path in documents else delegate.exists(path)

    override suspend fun ensureDir(dir: String) = delegate.ensureDir(dir)

    override suspend fun listDir(dir: String): List<String> = delegate.listDir(dir)

    override suspend fun stat(path: String): FileStat? =
        if (isDocument(path)) {
            documents[path]?.let {
                val size = if (reportDocumentSize) it.size.toLong() else 0L
                FileStat(path, lastModifiedEpochMillis = 0L, sizeBytes = size, isDirectory = false)
            }
        } else {
            delegate.stat(path)
        }

    override fun openRead(path: String): ByteSource {
        events += "open-read:$path"
        if (!isDocument(path)) {
            val source = delegate.openRead(path)
            val limit = localReadChunkBytes
            return if (limit == null) source else shortReads(source, limit)
        }
        val bytes = documents[path] ?: throw FileNotFoundException(path)
        return bytesSource(path, bytes)
    }

    override fun openWrite(path: String): ByteSink {
        events += "open-write:$path"
        if (isDocument(path)) {
            if (failDocumentOpen) throw IOException("the provider refuses to open the document")
            return documentSink(path)
        }
        if (failNextLocalWrite) {
            failNextLocalWrite = false
            throw IOException("the disk is full")
        }
        return localSink(path, delegate.openWrite(path))
    }

    /** The sink that writes a document, and the bytes it holds while it does. */
    private fun documentSink(uri: String): ByteSink {
        val written = ByteArrayOutputStream()
        return object : ByteSink {
            override fun write(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ) {
                val failAfter = failDocumentWriteAfterBytes
                if (failAfter != null && written.size() >= failAfter) {
                    throw IOException("the provider refuses the write")
                }
                written.write(buffer, offset, length)
                // The document holds what has been written so far, even when
                // the copy that follows it fails: a half-written document is
                // what the cleanup has to take away.
                documents[uri] = written.toByteArray()
                documentWrites += written.size()
                onDocumentWrite?.invoke(written.size())
            }

            override fun close() {
                events += "close-write:$uri"
                if (failDocumentClose) throw IOException("the provider refuses to close the document")
                // A document that is gone stays gone: closing a stream must
                // not bring back what the cleanup took away.
                if (uri in documents) documents[uri] = written.toByteArray()
            }
        }
    }

    /** The sink that writes a local file, and the bytes it wrote. */
    private fun localSink(
        path: String,
        sink: ByteSink,
    ): ByteSink {
        val written = ByteArrayOutputStream()
        return object : ByteSink {
            override fun write(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ) {
                sink.write(buffer, offset, length)
                written.write(buffer, offset, length)
            }

            override fun close() {
                sink.close()
                events += "close-write:$path"
                writtenFiles[path] = written.toByteArray()
            }
        }
    }

    /** The source that hands out a document's bytes, in pieces. */
    private fun bytesSource(
        path: String,
        bytes: ByteArray,
    ): ByteSource {
        var position = 0
        return object : ByteSource {
            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                if (position >= bytes.size) return -1
                val count = minOf(length, bytes.size - position)
                bytes.copyInto(buffer, offset, position, position + count)
                position += count
                return count
            }

            override fun close() {
                events += "close-read:$path"
            }
        }
    }

    private fun isDocument(path: String): Boolean = path.startsWith("content:")

    /** The source that hands out a file's bytes in pieces of [limit] bytes. */
    private fun shortReads(
        source: ByteSource,
        limit: Int,
    ): ByteSource =
        object : ByteSource {
            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int = source.read(buffer, offset, minOf(length, limit))

            override fun close() = source.close()
        }
}

/**
 * A codec that changes the account's files as the export copies them.
 */
class MutatingCodec(private val delegate: BackupCodec, private val onExport: suspend () -> Unit) :
    BackupCodec by delegate {
    override suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit> {
        onExport()
        return delegate.export(manifestBytes, payloadBytes, payloadEntryName, attachments, destPath, fs)
    }
}

/**
 * A codec whose copy dies half way.
 *
 * The archive is half written and then the disk gives up — the failure the
 * export has to survive without publishing anything.
 */
class FailingCodec(private val delegate: BackupCodec = JvmBackupCodec()) : BackupCodec by delegate {
    override suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit> {
        fs.writeBytes(destPath, byteArrayOf(0x50, 0x4B))
        return Result.failure(IOException("the disk is full"))
    }
}

/**
 * A codec that copies the archive and then waits to be cancelled.
 *
 * The wait is where the cancellation lands: the archive is on the disk, the
 * export has not published it, and the test cancels the export there —
 * without a timer and without a delay.
 */
class CancellingCodec(private val delegate: BackupCodec, private val copying: CompletableDeferred<Unit>) :
    BackupCodec by delegate {
    override suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit> {
        delegate.export(manifestBytes, payloadBytes, payloadEntryName, attachments, destPath, fs)
        copying.complete(Unit)
        awaitCancellation()
    }
}

/**
 * A codec whose copy of an attachment stops before the file's end.
 *
 * The archive is written whole, but the attachment's source is closed before
 * it is read to its end: the file that was copied has no digest, and the
 * export must refuse an archive that holds a file nobody compared with
 * anything.
 */
class UnreadAttachmentCodec(private val delegate: BackupCodec = JvmBackupCodec()) : BackupCodec by delegate {
    override suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit> {
        attachments.forEach { (_, sourcePath) -> fs.openRead(sourcePath).close() }
        return delegate.export(manifestBytes, payloadBytes, payloadEntryName, emptyList(), destPath, fs)
    }
}
