package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.auth.Session
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease

/**
 * The session of a lease, bound to the account the lease speaks for.
 *
 * ## What the guarantee is
 *
 * The engine hands the transport a lease it captured at the start of a cycle, and the
 * transport has to send that cycle's work as the account the lease belongs to. Two
 * accounts can be involved - the one the lease was minted for and the one the device
 * is signed in as - and the rule is that they have to be the same one, or the request
 * does not go out.
 *
 * The rule is not "the session is current". It is "the session is the account of this
 * lease": a lease of the previous account is refused after a switch, and a request
 * that was captured for an account stays with that account even when another one
 * becomes current before the request is dispatched.
 *
 * ## Why the session is read once, and why it is read first
 *
 * The dangerous shape is a check that reads the session and a dispatch that reads it
 * again: between the two the account may switch, and the request goes out under the
 * old lease with the new account's credentials. So there is exactly one read here, and
 * the token it produced is the token the request carries - the transport never asks
 * again. The read comes first because it is the step that must not be interrupted:
 * the app publishes the session as one value, and a value is read whole, whereas the
 * lease validation below talks to the database and can be resumed after a switch.
 *
 * ## What a switch does to a capture in flight
 *
 * The capture does three things, in this order:
 *
 * 1. it reads the session, once, without suspending;
 * 2. it asks which scope the lease speaks for, and whether it still holds;
 * 3. it compares the account of the session with the owner of the lease.
 *
 * A switch at any point of that sequence has one of two outcomes. A switch before the
 * capture is seen by the read or by the validation, and the capture is refused. A
 * switch after the capture leaves the captured token in the request, and the request
 * is the old account's - which is what the lease says it is. There is no third
 * outcome, because the credentials are never resolved twice.
 *
 * ## Why the switch needs no lock
 *
 * The account switch itself is not held under a lock while the request is in flight:
 * the network call is not part of the capture, and holding a lock across it would
 * block the sign-out of the very account the request belongs to.
 *
 * @param currentSession the session the app is signed in as, read without suspending.
 * @param leaseLiveness the answer to "is this lease still the live lease of its scope".
 */
class AccountBoundSyncSessionSource(
    private val currentSession: () -> Session?,
    private val leaseLiveness: LeaseLiveness,
) : SyncSessionSource {
    override suspend fun capture(lease: SyncScopeLease): SyncSession? {
        // The session is read once, and the read does not suspend: the app publishes
        // the session as one value, and a value that is read whole cannot be seen
        // half-applied.
        val signedIn = currentSession() as? Session.SignedIn ?: return null

        // The lease has to be the live lease of the scope it was minted for. This is
        // the check against the incarnation rows: a profile that was deleted, a
        // profile that was recreated and an account that was switched all leave a
        // lease behind that no longer holds.
        val scope = leaseLiveness.liveScopeOf(lease) ?: return null

        // The account of the session and the owner of the lease have to be the same
        // account. This is the comparison that makes the whole thing safe: it is the
        // only place where "whose work is this" and "whose credentials are these" meet,
        // and it is a comparison of two immutable values rather than a second lookup.
        if (signedIn.userId.value != scope.ownerId) return null

        return SyncSession(
            ownerId = signedIn.userId.value,
            accessToken = signedIn.accessToken,
        )
    }
}

/**
 * Whether a lease is still the live lease of a scope.
 *
 * The narrow door the session source asks through. It is a function rather than a
 * dependency on the issuer itself so that the guarantee can be tested against a
 * controllable answer, and so that this class says what it needs - the liveness of a
 * lease - instead of naming the machinery that answers it.
 */
fun interface LeaseLiveness {
    /**
     * The scope [lease] was minted for, when it is still the live lease of that
     * scope; null when the lease is stale or is not one of ours.
     *
     * The answer is a comparison against the live incarnation, never an inspection of
     * the lease's contents.
     */
    suspend fun liveScopeOf(lease: SyncScopeLease): SyncScope?
}
