package com.singularity.todo.core.linkpreview

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path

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
 */
class OkioPreviewImageStorage(private val fileSystem: FileSystem, private val directory: Path) : PreviewImageStorage {
    private val log: Logger = Logger.withTag("PreviewImageStorage")

    override suspend fun write(
        imageId: String,
        bytes: ByteArray,
    ): Boolean {
        fileSystem.createDirectories(directory)
        val path = pathOfId(imageId)
        val outcome = runCatchingCancellable { writeTo(path, bytes) }
        val failure = outcome.exceptionOrNull() ?: return true
        // The id is taken when the file is there. Anything else is a real failure,
        // and a failure that looks like a taken id would let a caller publish a
        // picture that was never written.
        if (fileSystem.exists(path)) return false
        throw failure
    }

    /**
     * Writes the bytes to [path] and leaves nothing behind when the write fails.
     *
     * Not a suspending function on purpose: it suspends nothing, and a function that
     * catches an [IOException] without the ceremony of a cancellation rethrow is one
     * the house rule about swallowed cancellation has no reason to touch.
     */
    private fun writeTo(
        path: Path,
        bytes: ByteArray,
    ) {
        val sink = fileSystem.sink(path, mustCreate = true)
        try {
            // Okio's `Sink` writes from a `Buffer`; the bytes are put in one first.
            val buffer = Buffer().apply { write(bytes) }
            sink.write(buffer, buffer.size)
            sink.flush()
        } catch (failure: IOException) {
            // A partial file is an orphan with a name nobody will look up. It is
            // removed here rather than left for the reconciler to find later.
            runCatchingCancellable { fileSystem.delete(path, mustExist = false) }
                .onFailure { cleanupFailure ->
                    // The partial file stays; the reconciler finds it by name on the
                    // next start. The failure is written down rather than dropped —
                    // a file nobody cleans up is a file nobody knows about.
                    log.w(cleanupFailure) { "A partial preview image could not be deleted" }
                }
            throw failure
        } finally {
            // The sink is closed here, and a close that fails is written down rather
            // than thrown: a throw from a finally would discard the failure that
            // got the write here in the first place.
            runCatchingCancellable { sink.close() }
                .onFailure { closeFailure ->
                    log.w(closeFailure) { "A preview image sink could not be closed" }
                }
        }
    }

    override suspend fun delete(imageId: String): Boolean {
        val path = pathOfId(imageId)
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
            StoredPreviewImage(id = name.removeSuffix(SUFFIX), sizeBytes = metadata.size ?: 0L)
        }
    }

    override suspend fun exists(imageId: String): Boolean = fileSystem.exists(pathOfId(imageId))

    override fun pathOf(imageId: String): String = pathOfId(imageId).toString()

    /** The file's own path — Okio's type, not the string the image loader wants. */
    private fun pathOfId(imageId: String): Path = directory / "$imageId$SUFFIX"

    private companion object {
        /** The one suffix every image file carries, so a stray file is not read as one. */
        const val SUFFIX = ".img"
    }
}
