package com.singularity.todo.feature.tags.data

import com.singularity.todo.core.database.SyncColumns
import com.singularity.todo.core.database.TagDao
import com.singularity.todo.core.database.TagEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.repository.assertCanWrite
import com.singularity.todo.core.repository.assertScopeAlive
import com.singularity.todo.core.repository.observeForCurrentUser
import com.singularity.todo.core.sync.SyncRepository
import com.singularity.todo.core.sync.SyncableEntity
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.syncScopeForScopedUserId
import com.singularity.todo.feature.tags.Tag
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tags.toTag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

/**
 * Room-backed production [TagsRepository].
 */
class TagsRepositoryImpl(
    private val tagDao: TagDao,
    private val clock: Clock,
    private val currentUser: ProfileAwareCurrentUser,
    private val syncRepository: SyncRepository,
    private val unitOfWork: UnitOfWork,
) : TagsRepository {
    // ── GenericUserScopedRepository ────────────────────────────────────────────

    override fun observeAll(): Flow<List<Tag>> =
        currentUser.observeForCurrentUser { uid ->
            tagDao.watchAll(uid.value).map { list -> list.map { it.toTag() } }
        }

    override fun observe(id: TagId): Flow<Tag?> =
        currentUser.observeForCurrentUser { uid ->
            tagDao.watchByIdForUser(id.value, uid.value).map { it?.toTag() }
        }

    override suspend fun get(id: TagId): Tag? {
        val uid = currentUser.scopedUserId.value
        return tagDao.getByIdForUser(id.value, uid.value)?.toTag()
    }

    override suspend fun create(item: Tag): Result<Tag> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                val uid = currentUser.scopedUserId.value.value
                val existing = tagDao.findByNameForUser(uid, item.name)
                if (existing != null) {
                    return@write existing.toTag()
                }
                tagDao.upsert(item.toEntity())
                item.also { syncRepository.enqueue(it).getOrThrow() }
            }
        }

    override suspend fun update(item: Tag): Result<Tag> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertCanWrite(entityId = item.syncId, entityUserId = item.userId)
                val uid = currentUser.scopedUserId.value.value
                val existing = tagDao.findByNameForUser(uid, item.name)
                if (existing != null && existing.id != item.id.value) {
                    // A tag with this name already exists — reuse it instead of
                    // creating a case/trim duplicate.
                    return@write existing.toTag()
                }
                tagDao.upsert(item.toEntity())
                item.also { syncRepository.enqueue(it).getOrThrow() }
            }
        }

    // ── Remote apply (pull handler) ────────────────────────────────────────────

    override suspend fun upsert(tag: Tag): Tag =
        unitOfWork.write {
            currentUser.assertScopeAlive(tag.userId)
            tagDao.upsert(tag.toEntity())
            tag
        }

    override suspend fun delete(id: TagId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                currentUser.assertScopeAlive(uid)
                val ts = clock.now().toEpochMilliseconds()
                val rows = tagDao.softDeleteForUser(id.value, ts, uid.value)
                require(rows > 0) { "Tag $id not found or not owned by user" }
                // Deletion propagates as state (deletedAt) rather than a tombstone, so
                // the trashed tag itself is pushed and the server converges.
                //
                // "if it is still there" rather than an early return: the return would
                // have to cross the unit-of-work boundary, which is not an inline
                // function and cannot be returned from non-locally. Same behaviour —
                // a row that vanished between the delete and the re-read pushes
                // nothing — and the delete still commits alone rather than not at all.
                val row = tagDao.getByIdForUser(id.value, uid.value)
                if (row != null) {
                    syncRepository.enqueue(row.toTag()).getOrThrow()
                }
            }
        }

    /**
     * Deletes the tag of [id] in the namespace of [owner].
     *
     * The owner is named rather than read: the ordinary delete resolves the
     * namespace from the ambient identity at the moment of the call, and the profile
     * can change between the moment the caller decided which namespace it was
     * talking about and the moment the row is found. Here the row is found by
     * [owner] itself, so the delete either takes the row of the namespace it names
     * or changes nothing.
     *
     * ## Nothing is queued here
     *
     * This is the apply of a delete that **arrived**: the server's own event, and
     * not the user's action. The server already holds the delete, so a patch queued
     * here would travel back as an echo of it under a new identity, and the account
     * would see a change that nobody asked for. So the namespace-bound delete
     * changes the local state of the namespace and stops there.
     *
     * The user's own delete is a different operation: it announces itself to the
     * server, and it queues its patch exactly as it always did.
     */
    override suspend fun deleteInNamespace(
        id: TagId,
        owner: UserId,
    ): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                currentUser.assertScopeAlive(owner)
                val ts = clock.now().toEpochMilliseconds()
                val rows = tagDao.softDeleteForUser(id.value, ts, owner.value)
                require(rows > 0) { "Tag $id not found or not owned by $owner" }
            }
        }

    // Scoped: the unscoped `watchById` returns another profile's tag, and — because it
    // also lacks the `deleted_at` filter — a soft-deleted one. See TagsReadIsolationTest.
    override fun observeTag(id: TagId): Flow<Tag?> =
        currentUser.observeForCurrentUser { uid ->
            tagDao.watchByIdForUser(id.value, uid.value).map { it?.toTag() }
        }

    // ── Profile wipe ────────────────────────────────────────────────────────────

    /**
     * Deletes every tag of the active profile — trashed ones included.
     *
     * The tombstone of each row is pushed before the delete, so the server converges
     * on the same set the device lost. The snapshot is taken *before* the delete:
     * afterwards the rows are gone and there is nothing left to describe.
     */
    override suspend fun deleteAllForUser(userId: UserId): Result<Int> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = userId.value
                val doomed = tagDao.listAllForUser(uid)
                val removed = tagDao.deleteAllForUser(uid)
                val now = clock.now()
                // One batch, one pass: the per-entity path wrote the sync clock to
                // disk for every tag it removed.
                val tombstones: List<SyncableEntity> =
                    doomed.map { row -> row.toTag().copy(deletedAt = now) }
                syncRepository.enqueue(tombstones, syncScopeForScopedUserId(userId)).getOrThrow()
                removed
            }
        }

    override suspend fun deleteAllForCurrentProfile(): Result<Int> = deleteAllForUser(currentUser.scopedUserId.value)

    // ── SoftDeletable ───────────────────────────────────────────────────────────

    override suspend fun restore(id: TagId): Result<Unit> =
        runCatchingCancellable {
            unitOfWork.write {
                val uid = currentUser.scopedUserId.value
                val ts = clock.now().toEpochMilliseconds()
                val rows = tagDao.restoreForUser(id.value, ts, uid.value)
                require(rows > 0) { "Tag $id not found, not owned by user, or not deleted" }
                val row = tagDao.getByIdForUser(id.value, uid.value)
                if (row != null) syncRepository.enqueue(row.toTag()).getOrThrow()
            }
        }
}

fun Tag.toEntity(): TagEntity =
    TagEntity(
        id = id.value,
        userId = userId.value,
        name = name,
        nameNormalized = name.trim().lowercase(),
        color = color,
        createdAt = createdAt.toEpochMilliseconds(),
        updatedAt = updatedAt.toEpochMilliseconds(),
        groupId = groupId?.value,
        sortOrder = sortOrder,
        deletedAt = deletedAt?.toEpochMilliseconds(),
        sync = SyncColumns(serverVersion = serverVersion, hlc = hlc?.encoded),
    )
