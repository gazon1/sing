package com.singularity.todo.test.helpers

import com.singularity.todo.core.sync.ProfileLifecycleApi
import com.singularity.todo.core.sync.ProfileLifecycleChange
import com.singularity.todo.core.sync.ProfileLifecycleProfile
import com.singularity.todo.core.sync.SyncProtocol
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The server half of the account-wide profile lifecycle protocol, shared by two instances.
 *
 * The rules it keeps are the ones the real migration keeps, because a fake that is more
 * forgiving than the server proves nothing:
 *
 * - a tombstoned profile id is never recreated — an upsert for it is refused with
 *   [SyncProtocol.PROFILE_DELETED], which is the permanent refusal the client retires
 *   instead of retrying;
 * - a repeated delete returns the tombstone that is already there, with the same
 *   lifecycle position, so a retried operation does not append a second event;
 * - the feed is the account's *current state* ordered by a monotonic position, not a
 *   replayable history: a profile that changed twice appears once, at its latest
 *   position.
 *
 * The owner is not a parameter, exactly as on the wire: the transport's session is the
 * owner. Both instances act as the same account, so one set of rows serves both.
 */
class SharedProfileLifecycleServer : ProfileLifecycleApi {
    private val mutex = Mutex()
    private val rows = LinkedHashMap<String, ServerRow>()
    private var sequence = 0L

    override suspend fun upsert(
        operationId: String,
        profile: ProfileLifecycleProfile,
    ): ProfileLifecycleChange =
        mutex.withLock {
            val existing = rows[profile.id]
            if (existing?.deletedAt != null) {
                throw IllegalStateException(SyncProtocol.PROFILE_DELETED)
            }
            if (existing != null && profile.updatedAt < existing.updatedAt) {
                return@withLock existing.toChange(cached = false, stale = true)
            }
            val row =
                ServerRow(
                    profileId = profile.id,
                    name = profile.name,
                    emoji = profile.emoji,
                    colorIdx = profile.colorIdx,
                    isDefault = profile.isDefault,
                    createdAt = profile.createdAt,
                    updatedAt = profile.updatedAt,
                    deletedAt = null,
                    lsn = ++sequence,
                )
            rows[profile.id] = row
            row.toChange(cached = false, stale = false)
        }

    override suspend fun delete(
        operationId: String,
        profileId: String,
    ): ProfileLifecycleChange =
        mutex.withLock {
            val existing = rows[profileId]
            if (existing?.deletedAt != null) {
                return@withLock existing.toChange(cached = true, alreadyDeleted = true)
            }
            val row =
                ServerRow(
                    profileId = profileId,
                    name = existing?.name.orEmpty(),
                    emoji = existing?.emoji,
                    colorIdx = existing?.colorIdx ?: 0,
                    isDefault = existing?.isDefault ?: false,
                    createdAt = existing?.createdAt ?: 0,
                    updatedAt = existing?.updatedAt ?: 0,
                    deletedAt = ++sequence,
                    lsn = sequence,
                )
            rows[profileId] = row
            row.toChange(cached = false, alreadyDeleted = false)
        }

    override suspend fun changesSince(
        sinceLsn: Long,
        limit: Int,
    ): List<ProfileLifecycleChange> =
        mutex.withLock {
            rows.values
                .filter { it.lsn > sinceLsn }
                .sortedBy { it.lsn }
                .take(limit)
                .map { it.toChange(cached = false) }
        }

    /** One profile's current lifecycle state, with the position of its last change. */
    private data class ServerRow(
        val profileId: String,
        val name: String,
        val emoji: String?,
        val colorIdx: Int,
        val isDefault: Boolean,
        val createdAt: Long,
        val updatedAt: Long,
        val deletedAt: Long?,
        val lsn: Long,
    ) {
        fun toChange(
            cached: Boolean,
            alreadyDeleted: Boolean = false,
            stale: Boolean = false,
        ): ProfileLifecycleChange =
            ProfileLifecycleChange(
                profileId = profileId,
                name = name,
                emoji = emoji,
                colorIdx = colorIdx,
                isDefault = isDefault,
                createdAt = createdAt,
                updatedAt = updatedAt,
                deletedAt = deletedAt,
                lifecycleLsn = lsn,
                cached = cached,
                alreadyDeleted = alreadyDeleted,
                stale = stale,
            )
    }
}
