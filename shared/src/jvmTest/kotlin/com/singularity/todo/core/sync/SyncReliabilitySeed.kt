package com.singularity.todo.core.sync

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.serialization.StableJson

/** Stable identities for real-database reliability scenarios. */
internal object SyncReliabilitySeed {
    const val OWNER = "reliability-owner"
    const val OTHER_OWNER = "reliability-other"
    const val LIVE_PROFILE = "reliability-live"
    const val DELETED_PROFILE = "reliability-deleted"

    val defaultScope = SyncScope(OWNER, DEFAULT_PROFILE_ID)
    val liveScope = SyncScope(OWNER, LIVE_PROFILE)
    val deletedScope = SyncScope(OWNER, DELETED_PROFILE)
    val otherScope = SyncScope(OTHER_OWNER, DEFAULT_PROFILE_ID)

    suspend fun plant(db: AppDatabase) {
        val profiles = db.profileDao()
        profiles.upsert(profile(DEFAULT_PROFILE_ID, isDefault = true))
        profiles.upsert(profile(LIVE_PROFILE))
        profiles.upsert(profile(DELETED_PROFILE))
        profiles.deleteById(DELETED_PROFILE)
        db.syncStateDao().insertIfAbsent(SyncStateEntity(OTHER_OWNER, DEFAULT_PROFILE_ID))
    }

    fun patch(
        scope: SyncScope,
        patchId: String = "reliability-patch",
        attempts: Int = 0,
    ): SyncOutboxEntity {
        val document =
            DeltaPatch(
                patchId = patchId,
                entityId = "entity-$patchId",
                entityType = DocType.Task,
                baseVersion = 0,
            )
        return SyncOutboxEntity(
            patchId = document.patchId,
            entityId = document.entityId,
            entityType = document.entityType.key,
            ownerId = scope.ownerId,
            profileId = scope.profileId,
            payload = StableJson.encodeToString(document),
            createdAt = 1L,
            attempts = attempts,
        )
    }

    private fun profile(
        id: String,
        isDefault: Boolean = false,
    ) = ProfileEntity(
        id = id,
        name = id,
        emoji = "",
        colorIdx = 0,
        isDefault = isDefault,
        createdAt = 1L,
        updatedAt = 1L,
        userId = OWNER,
    )
}
