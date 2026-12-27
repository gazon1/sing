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
 */
interface PreviewImageStorage {
    /**
     * Writes [bytes] as the image [imageId].
     *
     * @return `true` when the file was written, `false` when the id was already taken —
     *   in which case nothing was written and nothing was changed.
     */
    suspend fun write(
        imageId: String,
        bytes: ByteArray,
    ): Boolean

    /**
     * Deletes the image [imageId].
     *
     * @return `true` when a file was there and is gone now, `false` when there was none.
     */
    suspend fun delete(imageId: String): Boolean

    /** Every image the storage holds, with the size of each. */
    suspend fun list(): List<StoredPreviewImage>

    /** Whether the image [imageId] is there. */
    suspend fun exists(imageId: String): Boolean

    /** The path the image loader reads [imageId] from. */
    fun pathOf(imageId: String): String
}
