package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.sync.DEFAULT_PROFILE_ID
import com.singularity.todo.core.sync.SyncStateDao
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease

/**
 * Mints the lease of a scope and answers whether a lease is still live.
 *
 * ## Where the answer comes from
 *
 * The answer is the two incarnation rows the database keeps:
 * "sync_owner_incarnations" for the account and "profile_incarnations" for the profile.
 * An account that switched rotates its owner token, a profile that was recreated gets a
 * new profile token, and a profile that was deleted takes its row with it — so the
 * rows say which incarnation is live without anybody having to say so twice.
 *
 * ## Why the check is a read and not a flag
 *
 * A lease is compared, not trusted: the contract requires the adapter to *verify* the
 * lease at the write boundary and to reject the mutation when it no longer holds. The
 * verification is therefore a read of the incarnation rows, taken inside the same
 * transaction as the write it guards — a check outside the transaction would leave a
 * window in which the profile is deleted and the write lands anyway.
 *
 * @param stateDao the DAO that owns the incarnation rows and the per-scope state.
 */
class SyncScopeLeaseIssuer(private val stateDao: SyncStateDao) {
    /**
     * The lease of the live incarnation of [scope], or null when the scope is gone.
     *
     * Null means the profile the scope names is not there any more. A scope whose
     * profile was deleted has no lease, and a cycle without a lease does not touch it.
     */
    suspend fun mint(scope: SyncScope): RoomSyncScopeLease? {
        val ownerToken = ownerTokenOf(scope.ownerId) ?: return null
        val profileToken = profileTokenOf(scope) ?: return null
        return RoomSyncScopeLease(scope = scope, ownerToken = ownerToken, profileToken = profileToken)
    }

    /**
     * Whether [lease] is still the live lease of [scope].
     *
     * The comparison is against the incarnation rows, never against the contents of
     * the lease: a lease that compares unequal to the live token is stale, and the
     * caller has to reject the mutation without changing any state.
     *
     * A lease speaks for the scope it was minted for and for nothing else. The account
     * scope of the same owner is the one other scope it speaks for: it shares the owner
     * incarnation and has no profile incarnation of its own, so only the owner token is
     * asked about. Another profile of the same owner is a different incarnation, and the
     * lease says nothing about it — the profile exists or it does not, and neither fact
     * makes this lease valid for it.
     */
    suspend fun isLive(
        scope: SyncScope,
        lease: SyncScopeLease,
    ): Boolean {
        val ours = lease as? RoomSyncScopeLease
        if (ours == null || ours.scope.ownerId != scope.ownerId) return false
        val ownerToken = stateDao.ownerIncarnation(scope.ownerId)?.token ?: return false
        if (ownerToken != ours.ownerToken) return false
        return when {
            // The scope the lease was minted for: its incarnation is part of the lease.
            scope == ours.scope -> profileTokenOf(scope) == ours.profileToken

            // The account scope of the same owner: the owner incarnation is all it shares.
            scope.profileId.isEmpty() -> true

            // Another profile of the same owner: the lease knows nothing about it.
            else -> false
        }
    }

    /**
     * The lease of [lease] when it is one of ours and still live, or null.
     *
     * The narrow door every mutation goes through: a lease of another adapter, or a
     * lease whose incarnation has moved on, never reaches a write.
     */
    suspend fun requireLive(
        scope: SyncScope,
        lease: SyncScopeLease,
    ): RoomSyncScopeLease? {
        val ours = lease as? RoomSyncScopeLease ?: return null
        // The lease belongs to the scope it was minted for. A cycle that hands another
        // scope to a method of this port is not asking whether that scope is live — it
        // is asking the adapter to write under a lease that never spoke for it.
        if (ours.scope != scope) return null
        return if (isLive(scope, ours)) ours else null
    }

    /** The incarnation token of the account, creating the row when it has none. */
    private suspend fun ownerTokenOf(ownerId: String): String? {
        stateDao.ownerIncarnation(ownerId)?.let { return it.token }
        // An account that has never synced has no incarnation row yet. The row is
        // created on demand rather than refused: the first cycle of an account is the
        // one that creates it, and refusing it would leave the account unsyncable.
        stateDao.createOwnerIncarnation(ownerId)
        return stateDao.ownerIncarnation(ownerId)?.token
    }

    /**
     * The incarnation token of the profile the scope names, or null when the profile
     * is gone.
     *
     * The account scope names no profile, and the per-device default profile has no
     * deletable incarnation; both carry an empty token. A profile that is still there
     * but has no incarnation row yet carries an empty token as well — the row appears
     * with the next write to the profile, and the lease changes then, which stops the
     * cycle that was running rather than letting it write against a stale base.
     */
    private suspend fun profileTokenOf(scope: SyncScope): String? {
        val profileId = scope.profileId
        if (profileId.isEmpty() || profileId == DEFAULT_PROFILE_ID) return ""
        if (!stateDao.profileRowExists(profileId)) return null
        return stateDao.profileIncarnation(profileId)?.token.orEmpty()
    }
}
