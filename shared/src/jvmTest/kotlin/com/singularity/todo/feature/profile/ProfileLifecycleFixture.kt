package com.singularity.todo.feature.profile

import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.RoomUnitOfWork
import com.singularity.todo.core.database.TaskEntity
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.PatchRetryPolicy
import com.singularity.todo.core.sync.ProfileLifecycleApi
import com.singularity.todo.core.sync.ProfileLifecycleChange
import com.singularity.todo.core.sync.ProfileLifecycleMutationRecord
import com.singularity.todo.core.sync.ProfileLifecycleOperation
import com.singularity.todo.core.sync.ProfileLifecycleOutboxEntity
import com.singularity.todo.core.sync.ProfileLifecycleProfile
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.wipe.ContentResetResult
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.SequenceIdGenerator
import com.singularity.todo.test.helpers.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The fixtures the profile lifecycle tests share.
 *
 * The lifecycle has two halves — the local change a device makes, and the
 * account feed that carries it — and both are written against the same
 * fixtures. They live here so that neither half has to own them.
 */
open class ProfileLifecycleFixture {
    protected val ownerA = UserId("owner-a")
    protected val ownerB = UserId("owner-b")
    protected val p = ProfileId("profile-p")
    protected val q = ProfileId("profile-q")

    protected fun service(
        db: AppDatabase,
        owner: UserId,
        api: ProfileLifecycleApi,
        selection: ProfileRepository,
        resetter: ResetRecorder,
        clock: MutableClock,
        authRepository: AuthRepository? = null,
    ) = ProfileLifecycleSync(
        authRepository = authRepository ?: FakeAuthRepository(signedIn(owner)),
        api = api,
        stores =
            ProfileLifecycleStores(
                outboxDao = db.profileLifecycleOutboxDao(),
                stateDao = db.profileLifecycleStateDao(),
                tombstoneDao = db.profileTombstoneDao(),
                profileDao = db.profileDao(),
                syncOutboxDao = db.syncOutboxDao(),
                deadLetterDao = db.syncDeadLetterDao(),
                shadowDao = db.syncShadowDao(),
            ),
        profileRepository = selection,
        journal = journal(db, clock),
        unitOfWork = RoomUnitOfWork(db),
        runtime =
            ProfileLifecycleRuntime(
                idGenerator = SequenceIdGenerator("claim"),
                retryPolicy = PatchRetryPolicy(),
                clock = clock,
            ),
        resetterProvider = { resetter },
    )

    protected fun profileRepository(
        db: AppDatabase,
        owner: UserId,
        journal: ProfileLifecycleJournal,
        scope: CoroutineScope,
    ) = ProfileRepositoryImpl(
        profileDao = db.profileDao(),
        profileStateStore = null,
        clock = MutableClock(),
        scope = scope,
        collaborators =
            ProfileRepositoryCollaborators(
                contentResetterProvider = { ResetRecorder() },
                currentAccountIdProvider = { owner.value },
                unitOfWorkProvider = { RoomUnitOfWork(db) },
                lifecycleJournalProvider = { journal },
            ),
    )

    protected fun journal(
        db: AppDatabase,
        clock: MutableClock,
    ) = ProfileLifecycleJournalImpl(
        outboxDao = db.profileLifecycleOutboxDao(),
        tombstoneDao = db.profileTombstoneDao(),
        idGenerator = SequenceIdGenerator("operation"),
        clock = clock,
    )

    protected suspend fun seedProfile(
        db: AppDatabase,
        id: ProfileId,
        owner: UserId,
        isDefault: Boolean = false,
    ) {
        db.profileDao().upsert(
            ProfileEntity(
                id = id.value,
                name = "Profile ${id.value}",
                emoji = "🏠",
                colorIdx = 0,
                isDefault = isDefault,
                createdAt = id.value.length.toLong(),
                updatedAt = id.value.length.toLong(),
                userId = owner.value,
            ),
        )
    }

    protected fun signedIn(owner: UserId) =
        Session.SignedIn(
            userId = owner,
            email = "${owner.value}@example.com",
            accessToken = "access",
            refreshToken = "refresh",
        )

    protected fun tombstone(
        profileId: ProfileId,
        lsn: Long,
    ) = ProfileLifecycleChange(
        profileId = profileId.value,
        name = "Profile ${profileId.value}",
        lifecycleLsn = lsn,
        deletedAt = 1000L,
        updatedAt = 1000L,
        isDefault = true,
    )

    protected fun deleteIntent(
        owner: UserId,
        profileId: ProfileId,
        operationId: String,
        createdAt: Long,
    ) = ProfileLifecycleOutboxEntity(
        operationId = operationId,
        ownerId = owner.value,
        profileId = profileId.value,
        operation = ProfileLifecycleOperation.DELETE.wireName,
        payload =
            StableJson.encodeToString(
                ProfileLifecycleMutationRecord.serializer(),
                ProfileLifecycleMutationRecord(ProfileLifecycleOperation.DELETE.wireName),
            ),
        createdAt = createdAt,
    )

    protected fun upsertIntent(
        owner: UserId,
        profileId: ProfileId,
        operationId: String,
        createdAt: Long,
        updatedAt: Long,
    ) = ProfileLifecycleOutboxEntity(
        operationId = operationId,
        ownerId = owner.value,
        profileId = profileId.value,
        operation = ProfileLifecycleOperation.UPSERT.wireName,
        payload =
            StableJson.encodeToString(
                ProfileLifecycleMutationRecord.serializer(),
                ProfileLifecycleMutationRecord(
                    ProfileLifecycleOperation.UPSERT.wireName,
                    ProfileLifecycleProfile(
                        id = profileId.value,
                        name = "Profile ${profileId.value}",
                        emoji = "🏠",
                        colorIdx = 0,
                        isDefault = false,
                        createdAt = createdAt,
                        updatedAt = updatedAt,
                    ),
                ),
            ),
        createdAt = createdAt,
    )

    protected fun named(
        profileId: ProfileId,
        name: String,
        clock: MutableClock,
    ) = Profile(
        id = profileId,
        name = name,
        emoji = "🏠",
        colorIdx = 0,
        isDefault = false,
        createdAt = clock.now(),
        updatedAt = clock.now(),
    )

    protected fun documentPatch(
        owner: UserId,
        profileId: ProfileId,
    ) = SyncOutboxEntity(
        patchId = "patch-p",
        ownerId = owner.value,
        profileId = profileId.value,
        entityId = "task-p",
        entityType = "task",
        payload = "{}",
        createdAt = 1L,
    )

    protected fun task(
        id: String,
        user: UserId,
    ) = TaskEntity(
        id = id,
        title = id,
        description = null,
        priority = TaskPriority.None,
        kind = TaskKind.Task,
        projectId = null,
        dueDate = null,
        dueTime = null,
        startDate = null,
        startTime = null,
        endDate = null,
        endTime = null,
        accentColor = null,
        emoji = null,
        completedAt = null,
        archivedAt = null,
        createdAt = 0L,
        updatedAt = 0L,
        userId = user.value,
    )

    protected class ActiveSelection(initial: ProfileId) : ProfileRepository by FakeProfileRepository() {
        private val active = MutableStateFlow(initial)
        override val activeProfileId: StateFlow<ProfileId> = active
        val activations = mutableListOf<Pair<ProfileId, ProfileId>>()

        fun select(id: ProfileId) {
            active.value = id
        }

        override suspend fun activateAfterRemoteDeletion(
            deletedId: ProfileId,
            fallbackId: ProfileId,
        ): Result<Unit> {
            activations += deletedId to fallbackId
            if (active.value == deletedId) active.value = fallbackId
            return Result.success(Unit)
        }
    }

    protected class ResetRecorder(private val onReset: suspend (UserId) -> Unit = {}) : ContentResetter {
        val users = mutableListOf<UserId>()
        var fail: Boolean = false

        override suspend fun resetContent(afterCommit: ((suspend () -> Unit) -> Unit)?): ContentResetResult =
            error("the explicit identity is required")

        override suspend fun resetContentFor(
            user: UserId,
            afterCommit: ((suspend () -> Unit) -> Unit)?,
        ): ContentResetResult {
            users += user
            if (fail) error("cleanup failed")
            onReset(user)
            return ContentResetResult(emptyList())
        }
    }

    protected class FakeLifecycleApi(
        private val clock: MutableClock,
        initialChanges: List<ProfileLifecycleChange> = emptyList(),
    ) : ProfileLifecycleApi {
        private val changes = initialChanges.toMutableList()
        val deleteOperationIds = mutableListOf<String>()
        val upsertOperationIds = mutableListOf<String>()
        var deleteFailures: Int = 0
        var upsertFailures: Int = 0
        var alwaysReplay: Boolean = false
        var staleAnswer: ProfileLifecycleChange? = null
        var upsertGate: CompletableDeferred<Unit>? = null
        val upsertStarted = CompletableDeferred<Unit>()
        var deleteGate: CompletableDeferred<Unit>? = null
        val deleteStarted = CompletableDeferred<Unit>()

        override suspend fun upsert(
            operationId: String,
            profile: ProfileLifecycleProfile,
        ): ProfileLifecycleChange {
            upsertOperationIds += operationId
            if (!upsertStarted.isCompleted) upsertStarted.complete(Unit)
            upsertGate?.await()
            if (upsertFailures > 0) {
                upsertFailures--
                error("the response was lost")
            }
            staleAnswer?.let { return it }
            return profile.toChange(clock.millis)
        }

        override suspend fun delete(
            operationId: String,
            profileId: String,
        ): ProfileLifecycleChange {
            deleteOperationIds += operationId
            if (!deleteStarted.isCompleted) deleteStarted.complete(Unit)
            deleteGate?.await()
            if (deleteFailures > 0) {
                deleteFailures--
                // The server committed before the response was lost.
                error("response lost")
            }
            return ProfileLifecycleChange(
                profileId = profileId,
                name = "Deleted",
                deletedAt = clock.millis,
                lifecycleLsn = clock.millis,
            )
        }

        override suspend fun changesSince(
            sinceLsn: Long,
            limit: Int,
        ): List<ProfileLifecycleChange> =
            changes
                .filter { alwaysReplay || it.lifecycleLsn > sinceLsn }
                .sortedBy { it.lifecycleLsn }
                .take(limit)
    }
}

internal fun ProfileLifecycleProfile.toChange(lsn: Long) =
    ProfileLifecycleChange(
        profileId = id,
        name = name,
        emoji = emoji,
        colorIdx = colorIdx,
        isDefault = isDefault,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lifecycleLsn = lsn,
    )
