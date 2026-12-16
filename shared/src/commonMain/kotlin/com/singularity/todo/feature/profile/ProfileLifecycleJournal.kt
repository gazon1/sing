package com.singularity.todo.feature.profile

import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.ProfileLifecycleMutationRecord
import com.singularity.todo.core.sync.ProfileLifecycleOperation
import com.singularity.todo.core.sync.ProfileLifecycleOutboxDao
import com.singularity.todo.core.sync.ProfileLifecycleOutboxEntity
import com.singularity.todo.core.sync.ProfileLifecycleProfile
import com.singularity.todo.core.sync.ProfileTombstoneDao
import kotlin.time.Clock

/** The one writer of account-scoped profile lifecycle intentions. */
interface ProfileLifecycleJournal {
    suspend fun recordUpsert(
        ownerId: String,
        profile: Profile,
    )

    suspend fun recordDelete(
        ownerId: String,
        profileId: ProfileId,
    )

    suspend fun isTombstoned(
        ownerId: String,
        profileId: ProfileId,
    ): Boolean
}

class ProfileLifecycleJournalImpl(
    private val outboxDao: ProfileLifecycleOutboxDao,
    private val tombstoneDao: ProfileTombstoneDao,
    private val idGenerator: IdGenerator,
    private val clock: Clock,
) : ProfileLifecycleJournal {
    override suspend fun recordUpsert(
        ownerId: String,
        profile: Profile,
    ) {
        record(
            ownerId = ownerId,
            profileId = profile.id,
            operation = ProfileLifecycleOperation.UPSERT,
            profile =
                ProfileLifecycleProfile(
                    id = profile.id.value,
                    name = profile.name,
                    emoji = profile.emoji,
                    colorIdx = profile.colorIdx,
                    isDefault = profile.isDefault,
                    createdAt = profile.createdAt.toEpochMilliseconds(),
                    updatedAt = profile.updatedAt.toEpochMilliseconds(),
                ),
        )
    }

    override suspend fun recordDelete(
        ownerId: String,
        profileId: ProfileId,
    ) {
        record(
            ownerId = ownerId,
            profileId = profileId,
            operation = ProfileLifecycleOperation.DELETE,
            profile = null,
        )
    }

    override suspend fun isTombstoned(
        ownerId: String,
        profileId: ProfileId,
    ): Boolean = tombstoneDao.isTombstoned(ownerId, profileId.value)

    private suspend fun record(
        ownerId: String,
        profileId: ProfileId,
        operation: ProfileLifecycleOperation,
        profile: ProfileLifecycleProfile?,
    ) {
        require(ownerId.isNotBlank()) { "a lifecycle operation needs its account" }
        outboxDao.insert(
            ProfileLifecycleOutboxEntity(
                operationId = idGenerator.next(),
                ownerId = ownerId,
                profileId = profileId.value,
                operation = operation.wireName,
                payload =
                    StableJson.encodeToString(
                        ProfileLifecycleMutationRecord.serializer(),
                        ProfileLifecycleMutationRecord(operation.wireName, profile),
                    ),
                createdAt = clock.now().toEpochMilliseconds(),
            ),
        )
    }
}
