package com.singularity.todo.core.attachments

import com.singularity.todo.core.files.MimeTypes
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlin.time.Instant

/**
 * The parts of a file attachment: what the file is, not who owns it and not
 * when the row was made.
 *
 * A bundle because a file attachment needs more than a function may take as
 * arguments: the path, the mime type, the size, the checksum, the name, the
 * kind and the moment the row was made.
 */
data class FileAttachmentSpec(
    /** Where the file is on the device. */
    val localPath: String,
    /** The type of the file, as the storage told it. */
    val mimeType: String?,
    /** How many bytes the file holds. */
    val fileSizeBytes: Long,
    /** The checksum of the bytes, so a copy can be told from the original. */
    val checksum: String?,
    /** The name of the file, when the caller knows it. */
    val title: String = "",
    /**
     * The kind of the row. `null` leaves the decision to the mime type: an
     * image mime type makes an image, anything else makes a file.
     */
    val type: AttachmentType? = null,
    /**
     * The moment the row was made. `null` means it was made now.
     */
    val createdAt: Instant? = null,
)

/**
 * Creates attachment rows.
 *
 * What an attachment is — a link with a URL and a title, a file with a path, a
 * size and a mime type — is decided here and nowhere else. The repository used
 * to build both shapes inline, and the seed writer built a third by hand: three
 * places that had to agree about the same rules, and one of them was a writer
 * that had to remember what an attachment looked like.
 *
 * The factory is pure: it reads its arguments and returns a row. The id is an
 * argument rather than something the factory makes up, so the same inputs give
 * the same attachment and a test can say which one it meant.
 */
object AttachmentFactory {
    /**
     * The attachment that points at a URL.
     *
     * @param title the name the link was given. A link with no name of its own
     *   shows its URL instead.
     */
    fun url(
        taskId: TaskId,
        userId: UserId,
        id: AttachmentId,
        url: String,
        title: String?,
        now: Instant,
    ): Attachment =
        Attachment(
            id = id,
            taskId = taskId,
            userId = userId,
            type = AttachmentType.Url,
            url = url,
            title = title.orEmpty(),
            syncStatus = AttachmentSyncStatus.Pending,
            createdAt = now,
            updatedAt = now,
        )

    /**
     * The attachment that is a file on disk.
     *
     * @param file what the file is. Its [FileAttachmentSpec.type] decides the
     *   kind of the row when it says so, and its mime type decides it otherwise.
     * @param now the moment the row was touched.
     */
    fun file(
        taskId: TaskId,
        userId: UserId,
        id: AttachmentId,
        file: FileAttachmentSpec,
        now: Instant,
    ): Attachment =
        Attachment(
            id = id,
            taskId = taskId,
            userId = userId,
            type = file.type ?: typeFor(file.mimeType),
            title = file.title,
            localPath = file.localPath,
            fileSizeBytes = file.fileSizeBytes,
            mimeType = file.mimeType,
            checksum = file.checksum,
            syncStatus = AttachmentSyncStatus.Pending,
            createdAt = file.createdAt ?: now,
            updatedAt = now,
        )

    /**
     * The kind of attachment a mime type makes: an image is an image, anything
     * else is a file.
     */
    fun typeFor(mimeType: String?): AttachmentType =
        if (mimeType != null && MimeTypes.isImage(mimeType)) AttachmentType.Image else AttachmentType.File
}
