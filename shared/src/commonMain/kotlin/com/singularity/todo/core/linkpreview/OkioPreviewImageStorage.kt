package com.singularity.todo.core.linkpreview

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Sink

/**
 * The image storage, on Okio's filesystem.
 *
 * ## Why Okio
 *
 * The library needs to list a directory, ask how big a file is, write a file that did
 * not exist yet and delete a file — on Android and on the desktop, from common code.
 * Okio's [FileSystem] is the one filesystem API in this project that is already
 * multiplatform and already a dependency, so a consumer of the library gets a working
 * image store without writing a platform adapter of its own.
 *
 * ## What a consumer supplies
 *
 * A directory to write into, and the [FileSystem] to write it with. Nothing else: the
 * naming of the files, the write, the delete and the listing are all here.
 *
 * ## Why the write is create-new
 *
 * A file that is published in the metadata must not change under a reader, and a
 * half-written file must not be mistaken for a whole one. So a write creates the file
 * with "mustCreate" — the write fails rather than overwriting an id that is taken —
 * and a write that fails leaves nothing behind: the partial file is deleted rather than
 * left for somebody else to find.
 *
 * A write is finished only when the file is closed. The close is part of the write,
 * not a formality after it: a close that fails means the bytes are not safely on
 * disk, so the write failed and the image may not be published.
 *
 * A write that fails is a failed write whatever the failure was: the file it left
 * behind belongs to nobody, so it is removed on the way out. A write that is
 * cancelled is a failed write as well — and the cancellation reaches the caller as
 * a cancellation rather than as an ordinary error.
 *
 * ## An id is a name, not a path
 *
 * An id names one file in the storage's directory, and nothing else. So an id that
 * carries a separator, that steps out of the directory, that is absolute, or that
 * carries a character the platform reads as something other than a name is refused
 * before any file is touched: a metadata entry that was corrupted must not be able
 * to reach a file outside this directory. A refused id is never repaired into a
 * valid one — a repaired id would name somebody else's file.
 *
 * ## One owner, one process
 *
 * The storage takes no lock of its own, and it does not need one: the owner of the
 * directory — the cache — serialises the operations that would conflict with one
 * another, and every operation that reaches these bytes goes through it.
 *
 * The model that rests on is single-process ownership: one process owns the
 * directory, and the owner is the only writer. There is no cross-process lock, no
 * lock file and no platform-specific file locking here, and nothing in this class
 * claims to be safe against a second process writing into the same directory. Two
 * processes over one directory are not supported, and that is a stated limit rather
 * than an oversight.
 */
class OkioPreviewImageStorage(private val fileSystem: FileSystem, private val directory: Path) : PreviewImageStorage {
    private val log: Logger = Logger.withTag("PreviewImageStorage")

    override suspend fun write(
        imageId: String,
        bytes: ByteArray,
    ): Boolean {
        val path = pathOfIdOrNull(imageId) ?: return false
        fileSystem.createDirectories(directory)
        return writeTo(path, bytes)
    }

    /**
     * Writes the bytes to [path] and leaves nothing behind when the write fails.
     *
     * @return `false` when the id was already taken: nothing was written, and the
     *   file that is there was not touched.
     *
     * A write that is cancelled is a write that failed: the file it left behind
     * belongs to nobody, and it is removed before the cancellation goes on its way.
     * The cancellation itself is the failure the caller hears — it is not turned
     * into an ordinary error, and it is not swallowed by the cleanup.
     */
    private suspend fun writeTo(
        path: Path,
        bytes: ByteArray,
    ): Boolean {
        // A write that is cancelled before it starts must not start: the file it
        // would leave behind is a file nobody publishes and nobody cleans up.
        currentCoroutineContext().ensureActive()
        val sink = openSink(path) ?: return false
        // The write itself, with the cleanup that belongs to it, lives in a
        // function that is not a suspend function: a cancellation that ends the
        // write is a failed write, and the file it left behind is removed there
        // — before the cancellation goes on its way to the caller.
        writeBytes(sink, path, bytes, currentCoroutineContext()[Job])
        return true
    }

    /**
     * Writes the bytes into [sink], closes it, and leaves nothing behind when the
     * write failed.
     *
     * The sink is closed by `use`, and a close that fails is a failed write: the
     * bytes are not safely on disk, so the image may not be published. When the
     * write itself failed, the close failure is kept beside it and the write's own
     * failure is the one that is reported.
     *
     * Every failure that can come out of the sink is caught — the file is removed
     * before the failure goes on its way, so a failed write of any kind leaves no
     * file of its own behind. A failure that is not an exception (an out-of-memory
     * error, say) is not caught: the process is in no state to clean anything up,
     * and the reconciler finds the file on the next start.
     *
     * [job] is the job of the caller, and it is asked about the cancellation after
     * the bytes are on the disk: a write that was cancelled while the bytes were
     * on their way leaves a file that no entry will ever name.
     */
    private fun writeBytes(
        sink: Sink,
        path: Path,
        bytes: ByteArray,
        job: Job?,
    ) {
        try {
            sink.use { target ->
                // Okio's `Sink` writes from a `Buffer`; the bytes are put in one first.
                val buffer = Buffer().apply { write(bytes) }
                target.write(buffer, buffer.size)
                target.flush()
            }
            // The bytes are on the disk, but nobody is there to publish them: a
            // cancelled write leaves a file that no entry will ever name.
            job?.ensureActive()
        } catch (cancelled: CancellationException) {
            // A cancelled write is a failed write. The cancellation is not an
            // ordinary error and it is not swallowed: the caller hears it as a
            // cancellation, after the file it left behind has been removed.
            failWrite(path, cancelled)
        } catch (failure: IOException) {
            // A file that was not closed cleanly is an orphan with a name nobody
            // will look up. It is removed here rather than left for the reconciler
            // to find later.
            failWrite(path, failure)
        } catch (failure: RuntimeException) {
            // A failure that is neither an I/O failure nor a cancellation still
            // leaves a file behind — the sink was opened, so the file is there.
            // It is removed here too, and the failure the caller hears is the one
            // that happened, not the one that happened while cleaning up.
            failWrite(path, failure)
        }
    }

    /**
     * Removes the file a failed write left behind and reports the failure that
     * caused it.
     *
     * One place for every kind of failure, so the cleanup cannot differ from one
     * failure to the next: the file goes first, and the failure the caller hears
     * is the one the write had — a cancellation stays a cancellation, because the
     * very exception that was caught is the one that is thrown on.
     */
    private fun failWrite(
        path: Path,
        failure: Throwable,
    ): Nothing {
        cleanupPartial(path, failure)
        throw failure
    }

    /**
     * Opens the sink for [path], or answers null when the id is taken.
     *
     * The write is create-new, so a file that is already there is refused rather
     * than overwritten. The refusal is not a failure: nothing was written, and the
     * file that belongs to somebody else is left alone — it is not ours to delete.
     */
    private fun openSink(path: Path): Sink? =
        try {
            fileSystem.sink(path, mustCreate = true)
        } catch (failure: IOException) {
            // The id is taken when the file is there. Anything else is a real
            // failure, and a failure that looks like a taken id would let a caller
            // publish a picture that was never written.
            if (fileSystem.exists(path)) null else throw failure
        }

    /**
     * Removes the file a failed write left behind.
     *
     * The failure of the write is the one the caller hears. A cleanup that fails as
     * well is written down and attached to that failure — the file stays for the
     * reconciler to find on the next start, and the reason the write failed is not
     * lost under the reason the cleanup failed.
     *
     * The cleanup never replaces the failure it is cleaning up after: the caller
     * hears why the write failed, and the reason the cleanup failed rides beside it.
     *
     * The delete is a blocking call on a file that is already closed, so a
     * cancellation cannot interrupt it: the attempt is made even when the failure
     * that got us here is a cancellation.
     */
    private fun cleanupPartial(
        path: Path,
        failure: Throwable,
    ) {
        try {
            fileSystem.delete(path, mustExist = false)
        } catch (cleanupFailure: IOException) {
            reportCleanupFailure(failure, cleanupFailure)
        } catch (cleanupFailure: RuntimeException) {
            reportCleanupFailure(failure, cleanupFailure)
        }
    }

    /**
     * Writes down a cleanup that failed and hangs it beside the failure it was
     * cleaning up after.
     *
     * The partial file stays; the reconciler finds it by name on the next start.
     * The failure is written down rather than dropped — a file nobody cleans up is
     * a file nobody knows about — and it rides beside the write failure rather than
     * replacing it.
     */
    private fun reportCleanupFailure(
        failure: Throwable,
        cleanupFailure: Throwable,
    ) {
        // The reason the cleanup failed rides beside the reason the write failed:
        // the write failure is the one the caller hears, and the cleanup failure
        // must not take its place — not even by failing to be attached.
        try {
            failure.addSuppressed(cleanupFailure)
        } catch (suppressionFailure: RuntimeException) {
            log.w(suppressionFailure) { "The cleanup failure could not be attached to the write failure" }
        }
        log.w(cleanupFailure) { "A partial preview image could not be deleted" }
    }

    override suspend fun delete(imageId: String): Boolean {
        val path = pathOfIdOrNull(imageId) ?: return false
        // Okio's `delete` answers nothing, so the question "was there one?" is
        // asked first: the caller wants to know whether a file went away, not
        // whether the request was understood.
        if (!fileSystem.exists(path)) return false
        fileSystem.delete(path, mustExist = false)
        return true
    }

    override suspend fun list(): List<StoredPreviewImage> {
        val children = fileSystem.listOrNull(directory) ?: return emptyList()
        return children.mapNotNull { path ->
            val metadata = fileSystem.metadataOrNull(path) ?: return@mapNotNull null
            if (!metadata.isRegularFile) return@mapNotNull null
            val name = path.name
            if (!name.endsWith(SUFFIX)) return@mapNotNull null
            val id = name.removeSuffix(SUFFIX)
            // The listing answers the same question the other methods answer: is
            // this one of my images? A file whose name is not an id cannot be
            // written, deleted or looked up through this port, so it is not an
            // image of this storage — it is a file that happens to sit in the
            // directory. Listing it would hand the owner an id it can never
            // delete, and bytes it can never reclaim: the reconciler would try
            // to clean it on every start and fail every time.
            if (!isImageIdName(id)) return@mapNotNull null
            StoredPreviewImage(id = id, sizeBytes = metadata.size ?: 0L)
        }
    }

    override suspend fun exists(imageId: String): Boolean {
        val path = pathOfIdOrNull(imageId) ?: return false
        return fileSystem.exists(path)
    }

    override fun pathOf(imageId: String): String = pathOfId(imageId).toString()

    /**
     * The file's own path — Okio's type, not the string the image loader wants.
     *
     * The id is checked before the path is built, and the path is checked once it
     * is built: the file it names has to be inside the storage's directory, and
     * there is no second answer to give for an id that is not a file name.
     */
    private fun pathOfId(imageId: String): Path {
        require(isImageIdName(imageId)) {
            "A preview image id must name one file inside the storage directory"
        }
        val path = directory / "$imageId$SUFFIX"
        require(path.parent == directory) {
            "A preview image id must name one file inside the storage directory"
        }
        return path
    }

    /**
     * The path of [imageId], or null when the id is not the name of a file here.
     *
     * A refused id is written down: an id that is not a file name comes from
     * metadata that was corrupted somewhere else, and a storage that silently
     * ignores it hides that.
     */
    private fun pathOfIdOrNull(imageId: String): Path? {
        if (!isImageIdName(imageId)) {
            log.w { "A preview image id that is not the name of a file was refused" }
            return null
        }
        return pathOfId(imageId)
    }

    /**
     * Whether [imageId] is the name of one file and nothing else.
     *
     * A name may not be empty, may not be a step out of the directory ("." and
     * ".."), may not carry a separator — the platform's own or the other one, which
     * is a separator on some platforms and a letter on others — may not be
     * absolute, and may not carry a character the platform reads as something other
     * than a name: a drive letter, a control character, a null.
     */
    private fun isImageIdName(imageId: String): Boolean =
        imageId.isNotEmpty() &&
            imageId != "." &&
            imageId != ".." &&
            imageId.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() }

    private companion object {
        /** The one suffix every image file carries, so a stray file is not read as one. */
        const val SUFFIX = ".img"
    }
}
