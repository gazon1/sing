package com.singularity.todo.core.backup

import co.touchlab.kermit.Logger
import com.singularity.todo.core.attachments.AttachmentStorage
import com.singularity.todo.core.ids.nextId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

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
 * overwritten - the row rolls back, the file does not, and the account is
 * left with a file the database no longer describes.
 *
 * So the restore takes a copy of every file it is about to overwrite before
 * it writes anything, and gives the files back when the transaction does not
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
        lockPaths: Boolean = true,
    ) {
        for (file in files) {
            val copyPath = file.copyPath
            if (copyPath == null) {
                withPathLock(lockPaths) { storage.deleteFile(file.finalPath) }
                    .fold(
                        onSuccess = { deleted ->
                            if (!deleted) {
                                log.d { "The attachment file ${file.finalPath} was not there to give back" }
                            }
                        },
                        onFailure = { error ->
                            log.w(error) { "The attachment file ${file.finalPath} was not given back" }
                        },
                    )
            } else {
                withPathLock(lockPaths) {
                    storage.moveFile(copyPath, file.finalPath)
                }.onFailure { error ->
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
        lockPaths: Boolean = true,
    ) {
        for (file in files) {
            val copyPath = file.copyPath
            if (copyPath != null) {
                withPathLock(lockPaths) { storage.deleteFile(copyPath) }
                    .fold(
                        onSuccess = { deleted ->
                            if (!deleted) {
                                log.d { "The copy of the attachment file ${file.finalPath} was not there to remove" }
                            }
                        },
                        onFailure = { error ->
                            log.w(error) { "The copy of the attachment file ${file.finalPath} was not removed" }
                        },
                    )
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
 *
 * The copies belong to this restore alone: the path of a copy carries the
 * name of the restore that took it, so two restores of the same attachment do
 * not take each other's copies away.
 *
 * A planning that fails gives the copies it took back - in a `finally`, under
 * `NonCancellable`, so that a cancelled planning does not leave copies of the
 * account behind either.
 *
 * ## The files of the rows the account keeps
 *
 * A restore that keeps the rows the account holds does not write the file of
 * such a row either: the row stays as it is, its `localPath` stays as it is,
 * and the bytes on the disk stay as they are. So there is nothing to reserve
 * for it - and reserving it is worse than nothing: the copy of a file the
 * restore is not going to write can fail (the disk gave up, the path is not
 * there to be copied), and a restore that fails over a file it was never
 * going to touch fails over nothing.
 *
 * So the ids of the attachments the account holds are given to the planning,
 * and the planning leaves them alone. The files that really will be written
 * are still reserved, and a reservation that fails there is still fatal:
 * that file is about to be overwritten, and a copy that could not be taken is
 * a file the restore must not overwrite.
 */
internal suspend fun planRestoreFiles(
    storage: AttachmentStorage,
    payload: BackupPayload,
    attachmentBytes: Map<String, ByteArray>,
    log: Logger,
    lockPaths: Boolean = true,
    keptAttachmentIds: Set<String> = emptySet(),
): RestoreAttachmentPlan {
    val token = nextId()
    val files = mutableListOf<RestoreAttachmentFile>()
    var planned = false
    try {
        val writable =
            payload.attachments.filter { att ->
                val bytes = attachmentBytes["${att.id}.dat"]
                bytes != null && isIntact(att, bytes) && att.id !in keptAttachmentIds
            }
        for (att in writable) {
            val ext = att.mimeType?.substringAfterLast('/') ?: ""
            val finalPath = storage.localPathFor(att.taskId, att.id, ext)
            if (files.none { it.finalPath == finalPath }) {
                val copy = copyOfTheAccountFile(storage, att.taskId, att.id, ext, finalPath, token, lockPaths)
                val failure = copy.exceptionOrNull()
                if (failure != null) {
                    throw failure
                }
                files += RestoreAttachmentFile(finalPath, copy.getOrNull())
            }
        }
        planned = true
        return RestoreAttachmentPlan(files)
    } finally {
        if (!planned) {
            withContext(NonCancellable) {
                RestoreAttachmentPlan(files).release(storage, log, lockPaths)
            }
        }
    }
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
    token: String,
    lockPaths: Boolean,
): Result<String?> =
    withPathLock(lockPaths) {
        if (!storage.fileExists(finalPath)) {
            Result.success(null)
        } else {
            val path = storage.restoreBackupPathFor(taskId, id, ext, token)
            storage.copyFile(finalPath, path).map { copied -> if (copied) path else null }
        }
    }

private suspend fun <T> withPathLock(
    lockPaths: Boolean,
    block: suspend () -> T,
): T = if (lockPaths) AttachmentStorage.pathLock.withLock { block() } else block()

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
