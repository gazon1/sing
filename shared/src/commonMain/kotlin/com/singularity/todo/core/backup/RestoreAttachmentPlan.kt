package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentStorage

/**
 * One attachment file a restore is about to write.
 *
 * [copyPath] is the copy of the file as the account had it, or null when the
 * account had no such file - in which case the restore is the one that made
 * the file, and giving it back means taking it away.
 */
internal data class RestoreAttachmentFile(val finalPath: String, val copyPath: String?)

/**
 * The attachment files a restore is about to write, and what has to be given
 * back when the restore does not land.
 *
 * SQLite's rollback does not reach the disk. A restore that wrote a file and
 * then failed leaves the file behind, and a file the account already had is
 * overwritten - the row rolls back, the file does not, and the account is left
 * with a file the database no longer describes.
 *
 * So the restore takes a copy of every file it is about to overwrite before it
 * writes anything, and gives the files back when the transaction does not
 * land.
 */
internal class RestoreAttachmentPlan(val files: List<RestoreAttachmentFile>) {
    /**
     * Puts the files back the way the account had them.
     *
     * A file the account had is replaced by its copy; a file the restore
     * created is taken away. A file that cannot be given back is reported and
     * not thrown: the restore has already failed, and a second failure is
     * information about the first one, not a reason to hide it.
     */
    suspend fun giveBack(
        storage: AttachmentStorage,
        log: Logger,
    ) {
        for (file in files) {
            val copyPath = file.copyPath
            if (copyPath == null) {
                storage.deleteFile(file.finalPath).onFailure { error ->
                    log.w(error) { "The attachment file ${file.finalPath} was not given back" }
                }
            } else {
                storage.moveFile(copyPath, file.finalPath).onFailure { error ->
                    log.w(error) { "The attachment file ${file.finalPath} was not put back" }
                }
            }
        }
    }

    /**
     * Throws the copies away: the restore landed, and the files it wrote are
     * the ones the account has now.
     */
    suspend fun release(
        storage: AttachmentStorage,
        log: Logger,
    ) {
        for (file in files) {
            val copyPath = file.copyPath
            if (copyPath != null) {
                storage.deleteFile(copyPath).onFailure { error ->
                    log.w(error) { "The copy of the attachment file ${file.finalPath} was not removed" }
                }
            }
        }
    }
}

/**
 * The files a restore is about to write, and the copies of the ones the
 * account already has.
 *
 * The copies are taken before the restore writes anything: a file that cannot
 * be copied is a file the restore must not overwrite, so a restore that cannot
 * take the copy fails before it touches the account.
 */
internal suspend fun planRestoreFiles(
    storage: AttachmentStorage,
    payload: BackupPayload,
    attachmentBytes: Map<String, ByteArray>,
    log: Logger,
): RestoreAttachmentPlan {
    val files = mutableListOf<RestoreAttachmentFile>()
    val writable =
        payload.attachments.filter { att ->
            val bytes = attachmentBytes["${att.id}.dat"]
            bytes != null && isIntact(att, bytes)
        }
    for (att in writable) {
        val ext = att.mimeType?.substringAfterLast('/') ?: ""
        val finalPath = storage.localPathFor(att.taskId, att.id, ext)
        if (files.none { it.finalPath == finalPath }) {
            val copy = copyOfTheAccountFile(storage, att.taskId, att.id, ext, finalPath)
            val failure = copy.exceptionOrNull()
            if (failure != null) {
                RestoreAttachmentPlan(files).release(storage, log)
                throw failure
            }
            files += RestoreAttachmentFile(finalPath, copy.getOrNull())
        }
    }
    return RestoreAttachmentPlan(files)
}

/**
 * The copy of the file the account already had, if it had one.
 *
 * A file that cannot be copied is a file the restore must not overwrite, so
 * the failure travels to the caller, which gives the copies back and stops
 * the restore before it writes anything.
 */
private suspend fun copyOfTheAccountFile(
    storage: AttachmentStorage,
    taskId: String,
    id: String,
    ext: String,
    finalPath: String,
): Result<String?> =
    if (!storage.fileExists(finalPath)) {
        Result.success(null)
    } else {
        val path = storage.restoreBackupPathFor(taskId, id, ext)
        storage.copyFile(finalPath, path).map { copied -> if (copied) path else null }
    }

/**
 * Whether the bytes in the archive are the bytes the row describes.
 *
 * The payload carries the size and the checksum of every attachment, and
 * neither was checked: an entry that was truncated on the way in was written
 * to the disk and counted as restored. "Present" is not "intact" - the record
 * that says how big the file is and what it hashes to is in the same row as
 * the entry, and it was sitting there unused.
 *
 * A row that says nothing about the file cannot say it is damaged, so only
 * the emptiness of the entry is a verdict in that case - an entry with no
 * bytes is a truncated one.
 */
internal fun isIntact(
    att: AttachmentDto,
    bytes: ByteArray,
): Boolean {
    if (bytes.isEmpty()) return false
    val expectedChecksum = att.checksum
    if (expectedChecksum != null) {
        return BackupDomain.sha256Hex(bytes).equals(expectedChecksum, ignoreCase = true)
    }
    val expectedSize = att.fileSizeBytes
    return expectedSize <= 0L || bytes.size.toLong() == expectedSize
}
