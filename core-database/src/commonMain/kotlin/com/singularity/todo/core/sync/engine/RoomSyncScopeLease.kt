package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease

/**
 * The lease of one scope incarnation, minted by this adapter.
 *
 * ## What a lease is, and what this one is made of
 *
 * The contract's lease is an opaque token: the engine carries it unchanged through
 * the push, the pull, the event application, the storage mutations and the cursor
 * commit, and it asks the adapter — never the engine — whether the token is still
 * the live one. The engine compares leases by value (`capture(scope)?.lease == lease`),
 * so the lease has to be a value: two representations of the same incarnation must
 * compare equal, and two incarnations must not.
 *
 * This adapter mints the lease out of the two incarnation rows the database already
 * keeps — `sync_owner_incarnations.token` for the account and
 * `profile_incarnations.token` for the profile:
 *
 * - the **owner token** changes when the account switches (`rotateOwnerIncarnation`),
 *   so a lease minted before the switch does not match the lease minted after it;
 * - the **profile token** changes when the profile is recreated, and the row is gone
 *   altogether when the profile is deleted (the foreign key cascades), so a lease
 *   over a deleted profile does not match anything.
 *
 * That is why no new table and no new column are needed for the lease: the rows that
 * already answer "which incarnation is this?" answer it for the lease as well.
 *
 * ## Why the lease is not derived from the scope
 *
 * The contract says a lease must not be derivable from, or reversible into, a scope
 * identity. A lease built only from the scope would compare equal for a scope that was
 * deleted and recreated — the one case the lease exists to catch — so the incarnation
 * tokens are part of the value, and the scope alone is not enough to rebuild it.
 *
 * @property scope the scope the lease was minted for.
 * @property ownerToken the incarnation token of the account.
 * @property profileToken the incarnation token of the profile; empty for the account
 *   scope and for the per-device default profile, which has no deletable incarnation.
 */
data class RoomSyncScopeLease(val scope: SyncScope, val ownerToken: String, val profileToken: String) :
    SyncScopeLease {
    /**
     * The token every claim taken under this lease carries.
     *
     * It names the incarnation rather than the cycle, so a release can only give back
     * the claims of the lease it was handed: a claim of a recreated scope carries a
     * different token and is not touched by the release of the old one.
     *
     * The prefix keeps the engine's claims apart from the ones the app's own push path
     * takes, which are uuid-shaped and would otherwise be indistinguishable.
     */
    val claimToken: String
        get() = "$CLAIM_TOKEN_PREFIX$ownerToken:$profileToken"

    companion object {
        /** The prefix of every claim token this adapter writes. */
        const val CLAIM_TOKEN_PREFIX: String = "sync-engine-lease:"
    }
}
