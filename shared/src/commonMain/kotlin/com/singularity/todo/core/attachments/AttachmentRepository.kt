package com.singularity.todo.core.attachments

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.MimeTypes
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Repository for task attachments — files stored locally and URLs linked remotely.
 *
 * Two storage modes:
 * - **File attachment** ([saveFileAttachment]): saved to local disk via [AttachmentStorage],
 *   tracked with `AttachmentSyncStatus.Pending` for later remote sync.
 * - **URL attachment** ([addUrlAttachment]): stored as a URL + title, no local copy.
 *
 * All attachments are soft-deleted (`deletedAt` timestamp) and permanently removed
 * by a background sync job.
 */
interface AttachmentRepository {
    // ─── Generic CRUD (ambient user) ─────────────────────────────────────────

    /** All attachments for the current user. */
    fun observeAll(): Flow<List<Attachment>>

    /** Single attachment observation by [id] for the current user. */
    fun observe(id: AttachmentId): Flow<Attachment?>

    /** Get an attachment by [id] for the current user. */
    suspend fun get(id: AttachmentId): Attachment?

    /** Creates or updates an attachment. Returns the saved attachment. */
    suspend fun create(attachment: Attachment): Result<Attachment>

    /** Creates an attachment while the caller already owns [AttachmentStorage.pathLock]. */
    suspend fun createAssumingPathLock(attachment: Attachment): Result<Attachment> = create(attachment)

    /** Deletes an attachment by [id]. */
    suspend fun delete(id: AttachmentId): Result<Unit>

    /** Restores a soft-deleted attachment by [id]. */
    suspend fun restore(id: AttachmentId): Result<Unit>

    /** Hard-deletes soft-deleted attachments (and their files) to reclaim space. */
    suspend fun cleanupDeleted(olderThanMillis: Long = 0L): Result<Int>

    /** Alias for [cleanupDeleted]. */
    suspend fun purgeDeletedAttachments(olderThanMillis: Long = 0L): Result<Int> = cleanupDeleted(olderThanMillis)

    // ─── Domain methods ─────────────────────────────────────────────────────

    /** Emits all (non-deleted) attachments for the given task, scoped to the current user. */
    fun watchByTask(taskId: TaskId): Flow<List<Attachment>>

    /**
     * Copies a file from `sourcePath` into local attachment storage and creates a DB record.
     * The record is created with `syncStatus = Pending` — a sync job uploads it remotely.
     *
     * @param sourcePath Absolute path to the file to attach.
     * @param mimeType Detected or provided MIME type; auto-detected from extension if null.
     */
    suspend fun saveFileAttachment(
        taskId: TaskId,
        sourcePath: String,
        mimeType: String?,
    ): Result<Attachment>

    /**
     * Creates a URL attachment record — no local file is stored.
     * The URL is validated before insertion. Sync status is `Pending` by default.
     */
    suspend fun addUrlAttachment(
        taskId: TaskId,
        url: String,
        title: String?,
    ): Result<Attachment>
}

class AttachmentRepositoryImpl(
    private val dao: AttachmentDao,
    private val storage: AttachmentStorage,
    private val uploadService: StubAttachmentUploadService,
    private val clock: Clock,
    private val currentUser: ProfileAwareCurrentUser,
) : AttachmentRepository {
    // ─── Generic CRUD (ambient user) ─────────────────────────────────────────

    override fun observeAll(): Flow<List<Attachment>> =
        currentUser.observeForCurrentUser { uid ->
            dao.watchAll(uid.value).map { entities -> entities.map { it.toAttachment() } }
        }

    override fun observe(id: AttachmentId): Flow<Attachment?> =
        currentUser.observeForCurrentUser { uid ->
            dao.watchByIdForUser(id.value, uid.value).map { it?.toAttachment() }
        }

    override suspend fun get(id: AttachmentId): Attachment? {
        val uid = currentUser.scopedUserId.value
        return dao.getById(id.value, uid.value)?.toAttachment()
    }

    override suspend fun create(attachment: Attachment): Result<Attachment> =
        runCatchingCancellable {
            AttachmentStorage.pathLock.withLock {
                createAssumingPathLock(attachment).getOrThrow()
            }
        }

    override suspend fun createAssumingPathLock(attachment: Attachment): Result<Attachment> =
        runCatchingCancellable {
            // Stamp with the current user so a caller cannot inject attachments on behalf of another user.
            val owned = attachment.copy(userId = currentUser.scopedUserId.value)
            // A rebound path must still point at a file that exists on disk;
            // otherwise a cleanup that already removed it would leave a dangling row.
            owned.localPath?.takeIf { it.isNotBlank() }?.let { path ->
                require(storage.fileExists(path)) { "attachment file missing: $path" }
            }
            dao.upsert(owned.toEntity())
            owned
        }

    override suspend fun delete(id: AttachmentId): Result<Unit> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            val ts = clock.now().toEpochMilliseconds()
            val rows = dao.softDeleteForUser(id.value, ts, uid.value)
            require(rows > 0) { "Attachment $id not found or not owned by current user" }
            // Keep the file on disk so an undo can restore the row; eventual
            // cleanup is handled by the profile wipe / sync job.
            // shortcut: orphaned file remains after the undo window; delete it on
            // a timer or when the row is hard-deleted to reclaim space.
        }

    override suspend fun restore(id: AttachmentId): Result<Unit> =
        runCatchingCancellable {
            AttachmentStorage.pathLock.withLock {
                val uid = currentUser.scopedUserId.value
                val ts = clock.now().toEpochMilliseconds()
                val rows = dao.restoreForUser(id.value, ts, uid.value)
                require(rows > 0) { "Attachment $id not found or not owned by current user" }
            }
        }

    override suspend fun cleanupDeleted(olderThanMillis: Long): Result<Int> =
        runCatchingCancellable {
            AttachmentStorage.pathLock.withLock {
                val uid = currentUser.scopedUserId.value
                val rows = dao.listDeletedForUser(uid.value)
                var count = 0
                for (row in rows) {
                    val deletedAt = row.deletedAt
                    if (deletedAt != null && !(olderThanMillis > 0 && deletedAt >= olderThanMillis)) {
                        val path = row.localPath?.takeIf { it.isNotBlank() }
                        if (path != null && dao.listByLocalPath(path).isEmpty()) {
                            val result = storage.deleteFile(path)
                            if (result.isFailure) {
                                throw result.exceptionOrNull()
                                    ?: IllegalStateException("attachment file deletion failed: $path")
                            }
                        }
                        dao.deleteForUser(row.id, uid.value)
                        count++
                    }
                }
                count
            }
        }

    // ─── Domain methods ─────────────────────────────────────────────────────

    override fun watchByTask(taskId: TaskId): Flow<List<Attachment>> =
        currentUser.observeForCurrentUser { uid ->
            dao.watchByTaskForUser(taskId.value, uid.value).map { entities ->
                entities.map { it.toAttachment() }
            }
        }

    override suspend fun saveFileAttachment(
        taskId: TaskId,
        sourcePath: String,
        mimeType: String?,
    ): Result<Attachment> =
        runCatchingCancellable {
            AttachmentStorage.pathLock.withLock {
                val uid = currentUser.scopedUserId.value
                val id = AttachmentDomain.generateAttachmentId()
                val ext = AttachmentDomain.extractExtension(sourcePath)
                val detectedMime = mimeType ?: MimeTypes.fromExtension(ext)
                val now = clock.now()

                // Save to local storage
                val localPath = storage.saveFile(taskId.value, id.value, sourcePath, ext).getOrThrow()
                // Intentional degradation: a checksum failure must not fail the save —
                // the file is already on disk and losing the whole attachment over a
                // digest would be worse. The cost is that `checksum` is silently null,
                // so downstream dedupe/upload cannot rely on it. Surfacing this needs a
                // Logger in this class, which has no DI logger today; tracked in
                // docs/decisions/2026-09-27-write-layer-soundness.md (ledger #15).
                val checksum = storage.computeChecksum(localPath).getOrNull()
                val fileSizeBytes = storage.fileSize(localPath)

                val attachment =
                    Attachment(
                        id = id,
                        taskId = taskId,
                        userId = uid,
                        type = if (MimeTypes.isImage(detectedMime)) AttachmentType.Image else AttachmentType.File,
                        localPath = localPath,
                        fileSizeBytes = fileSizeBytes,
                        mimeType = detectedMime,
                        checksum = checksum,
                        syncStatus = AttachmentSyncStatus.Pending,
                        createdAt = now,
                        updatedAt = now,
                    )

                dao.upsert(attachment.toEntity())
                attachment
            }
        }

    override suspend fun addUrlAttachment(
        taskId: TaskId,
        url: String,
        title: String?,
    ): Result<Attachment> =
        runCatchingCancellable {
            val uid = currentUser.scopedUserId.value
            AttachmentDomain.validateUrl(url).getOrThrow()

            val id = AttachmentDomain.generateAttachmentId()
            val now = clock.now()

            val attachment =
                Attachment(
                    id = id,
                    taskId = taskId,
                    userId = uid,
                    type = AttachmentType.Url,
                    url = url,
                    title = title ?: "",
                    syncStatus = AttachmentSyncStatus.Pending,
                    createdAt = now,
                    updatedAt = now,
                )

            dao.upsert(attachment.toEntity())
            attachment
        }
}

// --- Mappers ---

private fun AttachmentEntity.toAttachment(): Attachment =
    Attachment(
        id = AttachmentId.fromString(id),
        taskId = TaskId.fromString(taskId),
        userId = UserId.fromString(userId),
        type = AttachmentType.fromString(type),
        url = url,
        title = title,
        localPath = localPath,
        remoteUrl = remoteUrl,
        fileSizeBytes = fileSizeBytes,
        mimeType = mimeType,
        checksum = checksum,
        syncStatus = AttachmentSyncStatus.fromString(syncStatus),
        createdAt = kotlin.time.Instant.fromEpochMilliseconds(createdAt),
        updatedAt = kotlin.time.Instant.fromEpochMilliseconds(updatedAt),
        deletedAt = deletedAt?.let { kotlin.time.Instant.fromEpochMilliseconds(it) },
        serverVersion = serverVersion,
        hlc = hlc,
    )

private fun Attachment.toEntity(): AttachmentEntity =
    AttachmentEntity(
        id = id.value,
        taskId = taskId.value,
        userId = userId.value,
        type = type.name,
        url = url,
        title = title,
        localPath = localPath,
        remoteUrl = remoteUrl,
        fileSizeBytes = fileSizeBytes,
        mimeType = mimeType,
        checksum = checksum,
        syncStatus = syncStatus.name,
        createdAt = createdAt.toEpochMilliseconds(),
        updatedAt = updatedAt.toEpochMilliseconds(),
        deletedAt = deletedAt?.toEpochMilliseconds(),
        serverVersion = serverVersion,
        hlc = hlc,
    )
