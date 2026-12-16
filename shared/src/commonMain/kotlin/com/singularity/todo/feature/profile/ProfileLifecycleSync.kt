package com.singularity.todo.feature.profile

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.database.ProfileDao
import com.singularity.todo.core.database.ProfileEntity
import com.singularity.todo.core.database.UnitOfWork
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.serialization.StableJson
import com.singularity.todo.core.sync.AccountLifecycleSync
import com.singularity.todo.core.sync.PatchRetryPolicy
import com.singularity.todo.core.sync.ProfileLifecycleApi
import com.singularity.todo.core.sync.ProfileLifecycleChange
import com.singularity.todo.core.sync.ProfileLifecycleMutationRecord
import com.singularity.todo.core.sync.ProfileLifecycleOperation
import com.singularity.todo.core.sync.ProfileLifecycleOutboxDao
import com.singularity.todo.core.sync.ProfileLifecycleStateDao
import com.singularity.todo.core.sync.ProfileLifecycleStateEntity
import com.singularity.todo.core.sync.ProfileTombstoneDao
import com.singularity.todo.core.sync.ProfileTombstoneEntity
import com.singularity.todo.core.sync.SyncDeadLetterDao
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxDao
import com.singularity.todo.core.sync.SyncProtocol
import com.singularity.todo.core.sync.SyncShadowDao
import com.singularity.todo.core.wipe.ContentResetter
import com.singularity.todo.feature.profile.domain.port.ProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlin.time.Clock

/** The database surfaces the lifecycle cycle needs, grouped so the constructor stays readable. */
data class ProfileLifecycleStores(
    val outboxDao: ProfileLifecycleOutboxDao,
    val stateDao: ProfileLifecycleStateDao,
    val tombstoneDao: ProfileTombstoneDao,
    val profileDao: ProfileDao,
    val syncOutboxDao: SyncOutboxDao,
    val deadLetterDao: SyncDeadLetterDao,
    val shadowDao: SyncShadowDao,
)

/** Clock, IDs and retry policy are one runtime concern, not three independent collaborators. */
data class ProfileLifecycleRuntime(val idGenerator: IdGenerator, val retryPolicy: PatchRetryPolicy, val clock: Clock)

/**
 * Pushes and applies account-wide profile lifecycle changes.
 *
 * This runs before document sync. The account is the signed-in session, not the active
 * profile, so a deletion is visible even when another profile is selected.
 */
class ProfileLifecycleSync(
    private val authRepository: AuthRepository,
    private val api: ProfileLifecycleApi,
    private val stores: ProfileLifecycleStores,
    private val profileRepository: ProfileRepository,
    private val journal: ProfileLifecycleJournal,
    private val unitOfWork: UnitOfWork,
    private val runtime: ProfileLifecycleRuntime,
    private val resetterProvider: () -> ContentResetter?,
) : AccountLifecycleSync {
    /** The tag this class logs under; a property, so the constructor stays a seam. */
    private val log = Logger.withTag("ProfileLifecycleSync")

    override suspend fun syncOnce(): Result<Unit> =
        runCatchingCancellable {
            val ownerId = signedInOwner() ?: return@runCatchingCancellable
            // A delivery that failed stays queued with a backoff, and the pull that
            // carries the deletions this device has not seen yet must not wait for it:
            // the rows behind the failed one are delivered in the same batch, and the
            // documents are the account's real payload.
            flush(ownerId).onFailure { failure ->
                log.w { "a profile lifecycle delivery failed: ${failure.message}" }
            }
            pull(ownerId).getOrThrow()
        }

    private fun signedInOwner(): String? =
        (authRepository.currentSession.value as? Session.SignedIn)?.userId?.value?.takeIf { it.isNotBlank() }

    private fun requireCurrentOwner(ownerId: String) {
        val current =
            (authRepository.currentSession.value as? Session.SignedIn)?.userId?.value
        if (current != ownerId) {
            error("The signed-in account changed during a profile lifecycle sync")
        }
    }

    @Suppress("TooGenericExceptionCaught") // every transport failure below is retryable here
    private suspend fun flush(ownerId: String): Result<Unit> =
        runCatchingCancellable {
            val pending =
                stores.outboxDao
                    .getPending(
                        runtime.clock.now().toEpochMilliseconds(),
                        ownerId,
                    ).take(PUSH_BATCH_SIZE)
            if (pending.isEmpty()) return@runCatchingCancellable

            val claimToken = runtime.idGenerator.next()
            stores.outboxDao.claim(pending.map { it.operationId }, ownerId, claimToken)
            var failure: Throwable? = null
            try {
                for (row in pending) {
                    val record = StableJson.decodeFromString<ProfileLifecycleMutationRecord>(row.payload)
                    try {
                        when (record.operation) {
                            ProfileLifecycleOperation.UPSERT.wireName -> {
                                val profile =
                                    record.profile
                                        ?: error("Lifecycle upsert ${row.operationId} has no profile")
                                requireCurrentOwner(ownerId)
                                val answer = api.upsert(row.operationId, profile)
                                requireCurrentOwner(ownerId)
                                applyServerAnswer(ownerId, answer)
                            }

                            ProfileLifecycleOperation.DELETE.wireName -> {
                                requireCurrentOwner(ownerId)
                                api.delete(row.operationId, row.profileId)
                                requireCurrentOwner(ownerId)
                            }

                            else -> {
                                error("Unknown lifecycle operation '${record.operation}'")
                            }
                        }
                        stores.outboxDao.acknowledge(row.operationId, ownerId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // An upsert that lost to a deletion is already settled: the tombstone
                        // is authoritative, and retrying the metadata can never win.
                        if (record.operation == ProfileLifecycleOperation.UPSERT.wireName && e.isProfileDeleted()) {
                            stores.outboxDao.acknowledge(row.operationId, ownerId)
                            continue
                        }
                        val attempts = (stores.outboxDao.attemptsOf(row.operationId, ownerId) ?: row.attempts) + 1
                        stores.outboxDao.markFailed(
                            id = row.operationId,
                            ownerId = ownerId,
                            error = e.message ?: e::class.simpleName.orEmpty(),
                            nextAttemptAt =
                                runtime.clock.now().toEpochMilliseconds() + runtime.retryPolicy.delayFor(attempts),
                            claimToken = claimToken,
                        )
                        // The batch continues: one operation that cannot be delivered
                        // must not strand the ones queued behind it.
                        if (failure == null) failure = e
                    }
                }
            } finally {
                stores.outboxDao.release(pending.map { it.operationId }, ownerId, claimToken)
            }
            failure?.let { throw it }
        }

    /**
     * Applies the server's answer to a lifecycle mutation.
     *
     * The server keeps the row whose `updatedAt` is the newer one and says so in the
     * answer: `stale` means the update it was sent lost, and the answer carries the row
     * that won; `cached` means this operation was already applied and the answer is the
     * row as it stands now. Dropping either answer would leave this device showing a
     * rename the server never accepted, and no pull would correct it — the row's
     * lifecycle position did not move, so the feed stays silent about it.
     */
    private suspend fun applyServerAnswer(
        ownerId: String,
        answer: ProfileLifecycleChange,
    ) {
        if (!answer.stale && !answer.cached) return
        applyUpsert(ownerId, answer)
    }

    private suspend fun pull(ownerId: String): Result<Unit> =
        runCatchingCancellable {
            stores.stateDao.insertIfAbsent(ProfileLifecycleStateEntity(ownerId))
            var cursor = stores.stateDao.get(ownerId)?.lastLsn ?: 0L
            var pages = 0
            do {
                requireCurrentOwner(ownerId)
                val changes = api.changesSince(cursor, PULL_PAGE_SIZE)
                requireCurrentOwner(ownerId)
                for (change in changes) {
                    requireCurrentOwner(ownerId)
                    applyAndAdvance(ownerId, change)
                    cursor = maxOf(cursor, change.lifecycleLsn)
                }
                pages++
            } while (changes.size == PULL_PAGE_SIZE && pages < MAX_PULL_PAGES)
        }

    private suspend fun applyAndAdvance(
        ownerId: String,
        change: ProfileLifecycleChange,
    ) {
        // The registrar is handed down: the reset of a deleted profile deletes files
        // that a rollback cannot bring back, and this transaction owns the wipe.
        unitOfWork.writeWithAfterCommit { registerAfterCommit ->
            if (change.deletedAt != null) {
                applyTombstone(ownerId, change, registerAfterCommit)
            } else {
                applyUpsert(ownerId, change)
            }
            stores.stateDao.advance(ownerId, change.lifecycleLsn)
        }
    }

    private suspend fun applyUpsert(
        ownerId: String,
        change: ProfileLifecycleChange,
    ) {
        if (stores.tombstoneDao.isTombstoned(ownerId, change.profileId)) return
        // The local table keys a profile by its id alone, so a row another account left
        // behind is a leftover of the account this device has since replaced — every
        // account's default profile is literally called `default`. The feed is
        // account-scoped and authoritative, so the row becomes this account's row
        // rather than ending the feed: one row must not be able to stop the account's
        // whole sync.
        stores.profileDao.upsert(change.toEntity(ownerId))
    }

    private suspend fun applyTombstone(
        ownerId: String,
        change: ProfileLifecycleChange,
        registerAfterCommit: (suspend () -> Unit) -> Unit,
    ) {
        val pending =
            stores.syncOutboxDao.watchPending().first().filter {
                it.ownerId == ownerId && it.profileId == change.profileId
            }
        val failedAt = runtime.clock.now().toEpochMilliseconds()
        pending.forEach { patch ->
            stores.deadLetterDao.insert(
                SyncDeadLetterEntity(
                    patchId = patch.patchId,
                    ownerId = patch.ownerId,
                    entityId = patch.entityId,
                    entityType = patch.entityType,
                    payload = patch.payload,
                    createdAt = patch.createdAt,
                    failedAt = failedAt,
                    attempts = maxOf(patch.attempts, runtime.retryPolicy.maxAttempts),
                    lastError = SyncProtocol.PROFILE_DELETED,
                ),
            )
        }

        resetterProvider()
            ?.resetContentFor(
                scopedUserIdFor(ProfileId.fromString(change.profileId), UserId(ownerId)),
                registerAfterCommit,
            )

        // The reset queues ordinary document tombstones of its own, with new patch ids.
        // The server already removed that profile's rows in the lifecycle transaction, so
        // nothing for this profile is sent again — the whole scope goes, not only the
        // patches captured before the reset, or the reset's own copies would be pushed
        // and refused one by one.
        stores.syncOutboxDao.deleteForScope(ownerId, change.profileId)
        stores.shadowDao.clearScope(ownerId, change.profileId)
        stores.profileDao.deleteForUser(change.profileId, ownerId)

        val fallback = ensureFallback(ownerId, change.profileId)
        stores.tombstoneDao.upsert(
            ProfileTombstoneEntity(
                ownerId = ownerId,
                profileId = change.profileId,
                deletedAt = change.deletedAt ?: failedAt,
                lifecycleLsn = change.lifecycleLsn,
                recoveredPatchCount = pending.size,
            ),
        )
        profileRepository.activateAfterRemoteDeletion(ProfileId.fromString(change.profileId), fallback).getOrThrow()
    }

    private suspend fun ensureFallback(
        ownerId: String,
        deletedProfileId: String,
    ): ProfileId {
        val remaining = stores.profileDao.listOwnedBy(ownerId)
        val active = profileRepository.activeProfileId.value.value
        val selected =
            remaining.firstOrNull { it.id == active }
                ?: remaining.firstOrNull { it.isDefault }
                ?: remaining.firstOrNull()
        if (selected != null) return ProfileId.fromString(selected.id)

        val now = runtime.clock.now()
        val fallback =
            Profile(
                id = ProfileId.generate(),
                name = "Personal",
                emoji = "🏠",
                colorIdx = 0,
                isDefault = true,
                createdAt = now,
                updatedAt = now,
            )
        check(fallback.id.value != deletedProfileId) { "The fallback profile reused a tombstoned id" }
        stores.profileDao.upsert(
            ProfileEntity(
                id = fallback.id.value,
                name = fallback.name,
                emoji = fallback.emoji,
                colorIdx = fallback.colorIdx,
                isDefault = true,
                createdAt = now.toEpochMilliseconds(),
                updatedAt = now.toEpochMilliseconds(),
                userId = ownerId,
            ),
        )
        journal.recordUpsert(ownerId, fallback)
        return fallback.id
    }

    private fun ProfileLifecycleChange.toEntity(ownerId: String): ProfileEntity =
        ProfileEntity(
            id = profileId,
            name = name,
            emoji = emoji.orEmpty(),
            colorIdx = colorIdx,
            isDefault = isDefault,
            createdAt = createdAt,
            updatedAt = updatedAt,
            userId = ownerId,
        )

    private fun Throwable.isProfileDeleted(): Boolean = message?.contains(SyncProtocol.PROFILE_DELETED) == true

    private companion object {
        const val PUSH_BATCH_SIZE = 100
        const val PULL_PAGE_SIZE = 100
        const val MAX_PULL_PAGES = 1000
    }
}
