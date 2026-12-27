package com.singularity.todo.test.fakes

import com.singularity.todo.core.linkpreview.PreviewImageStorage
import com.singularity.todo.core.linkpreview.StoredPreviewImage

/**
 * The picture store, in memory.
 *
 * The cache's own tests do not need a disk: they need to know which files exist,
 * how big they are and which of them a write leaves behind. This answers those
 * questions, and can be made to fail on purpose — a write that is interrupted and a
 * delete that is refused are the two failures the cache has to survive.
 */
class FakePreviewImageStorage : PreviewImageStorage {
    private val files = mutableMapOf<String, ByteArray>()

    /** When true, every write fails as if the disk had said no. */
    var writesFail = false

    /** When true, every delete fails as if the file were held by somebody else. */
    var deletesFail = false

    /** When true, every listing fails as if the directory could not be read. */
    var listingsFail = false

    override suspend fun write(
        imageId: String,
        bytes: ByteArray,
    ): Boolean {
        if (writesFail) error("The picture could not be written")
        if (imageId in files) return false
        files[imageId] = bytes
        return true
    }

    override suspend fun delete(imageId: String): Boolean {
        if (deletesFail) error("The picture could not be deleted")
        return files.remove(imageId) != null
    }

    override suspend fun list(): List<StoredPreviewImage> {
        if (listingsFail) error("The pictures could not be listed")
        return files.map { (id, bytes) -> StoredPreviewImage(id = id, sizeBytes = bytes.size.toLong()) }
    }

    override suspend fun exists(imageId: String): Boolean = imageId in files

    override fun pathOf(imageId: String): String = "/previews/$imageId.img"

    /** The bytes of the picture [imageId], or null when there is none. */
    fun bytesOf(imageId: String): ByteArray? = files[imageId]

    /** The bytes of the picture at [path], or null when there is none. */
    fun bytesAt(path: String): ByteArray? {
        val name = path.substringAfterLast('/')
        return files[name.removeSuffix(".img")]
    }

    /** The names of the pictures held here. */
    fun ids(): Set<String> = files.keys.toSet()

    /**
     * Puts a picture here without anybody publishing it.
     *
     * This is what a process that died between writing a file and naming it in the
     * metadata leaves behind.
     */
    fun putUnpublished(
        imageId: String,
        bytes: ByteArray,
    ) {
        files[imageId] = bytes
    }
}
