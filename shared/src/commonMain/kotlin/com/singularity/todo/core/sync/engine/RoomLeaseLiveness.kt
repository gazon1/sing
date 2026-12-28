package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease

/**
 * The liveness of a lease, answered by the database's incarnation rows.
 *
 * ## What it answers, and what it does not
 *
 * It answers one question: which scope does this lease speak for, and does it still
 * hold? The answer comes from the two rows the database already keeps - the account's
 * incarnation and the profile's - so no new table and no new column are needed, and
 * a lease minted before an account switch or before a profile was recreated does not
 * match the live one.
 *
 * It does not answer "which account is signed in". That is the session's business,
 * and keeping the two apart is what lets the session source compare them instead of
 * assuming they agree.
 *
 * ## Why the scope comes out of the answer
 *
 * A lease that no longer holds speaks for no scope at all, so the scope and the
 * liveness are one answer rather than two: the caller gets the scope to work with, or
 * nothing at all.
 *
 * @param issuer the issuer that mints the leases and reads the incarnation rows.
 */
class RoomLeaseLiveness(private val issuer: SyncScopeLeaseIssuer) : LeaseLiveness {
    override suspend fun liveScopeOf(lease: SyncScopeLease): SyncScope? {
        // A lease of another adapter is not a lease this adapter may answer for: the
        // scope it was minted for is unknown here, and a scope nobody can name is a
        // scope nobody may write to.
        val ours = lease as? RoomSyncScopeLease ?: return null
        // The lease is asked about its own scope: the issuer compares the lease with
        // the live incarnation of that scope, and a lease that was minted for another
        // scope does not speak for this one.
        return ours.scope.takeIf { issuer.isLive(it, ours) }
    }
}
