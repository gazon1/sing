package com.singularity.todo.core.linkpreview

/**
 * One image file, as the storage sees it.
 *
 * @property id the immutable name of the file. Nothing rewrites a file under an id
 *   that is already published, so an id names one set of bytes for ever.
 * @property sizeBytes how many bytes the file holds, for the disk budget.
 */
data class StoredPreviewImage(val id: String, val sizeBytes: Long)

/**
 * Where the preview images are kept.
 *
 * ## What lives here and what lives in the cache
 *
 * The **cache** owns the policy: which image belongs to which entry, when an image
 * is evicted, and what the aggregate disk budget is. The **storage** owns the bytes:
 * writing one file, deleting one file, and saying what is there and how big it is.
 *
 * The split is what lets the cache be tested without a disk and the storage be tested
 * against a real one — and it is why a consumer of the library does not have to write
 * a filesystem adapter of its own: [OkioPreviewImageStorage] is the implementation,
 * and all a consumer supplies is a directory to write into.
 *
 * ## Ids are immutable
 *
 * An id names one file, and a write under an id that already exists is refused rather
 * than allowed to overwrite. A published image is therefore never changed under the
 * feet of a reader: a new picture is a new file, and the old one is deleted only
 * after the metadata has stopped pointing at it.
 *
 * ## An id is a name, not a path
 *
 * An id names one file inside the storage's directory. An id that is not a plain
 * file name — one that carries a separator, that steps out of the directory, that is
 * absolute — names nothing here: the storage refuses it rather than reaching a file
 * that belongs to somebody else. A refused id is never repaired into a valid one.
 *
 * ## One owner, one process
 *
 * The storage holds bytes and nothing else. It keeps no lock of its own, because the
 * owner of the directory — the cache — is the one that serialises the operations
 * which conflict with one another: a write, a delete and a listing of the same
 * directory at the same time. Every operation that reaches these bytes goes through
 * that owner.
 *
 * The model this rests on is **single-process ownership**: one process owns the
 * directory and is the only writer in it. There is no cross-process lock, no lock
 * file and no platform-specific file locking in this port, and nothing here claims
 * to be safe against a second process writing into the same directory. Two processes
 * over one directory are not supported — that is a stated limit, not an oversight.
 *
 * What makes the single-process model safe is not a lock but the order of the steps:
 * the file is written whole, the metadata that names it is published, and only then
 * is the file it replaces deleted. A process that dies between those steps leaves an
 * orphan file behind, and the orphan is found and removed by the reconciliation at
 * the next start. The reconciliation is the recovery from an abrupt end; it is not a
 * transaction spanning the metadata and the filesystem, and it does not make one.
 */
interface PreviewImageStorage {
    /**
     * Writes [bytes] as the image [imageId].
     *
     * @return `true` when the file was written, `false` when the id was already taken —
     *   in which case nothing was written and nothing was changed — or when the id is
     *   not a file name at all, which is refused the same way: nothing is written and
     *   nothing is changed.
     */
    suspend fun write(
        imageId: String,
        bytes: ByteArray,
    ): Boolean

    /**
     * Deletes the image [imageId].
     *
     * @return `true` when a file was there and is gone now, `false` when there was none
     *   — or when the id names no file here.
     */
    suspend fun delete(imageId: String): Boolean

    /** Every image the storage holds, with the size of each. */
    suspend fun list(): List<StoredPreviewImage>

    /** Whether the image [imageId] is there. An id that is not a file name names no image. */
    suspend fun exists(imageId: String): Boolean

    /**
     * The path the image loader reads [imageId] from.
     *
     * @throws IllegalArgumentException when the id is not a file name — there is no
     *   path to give for it, and a path that pointed somewhere else would be worse
     *   than no path at all.
     */
    fun pathOf(imageId: String): String
}
