package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncScopeLease

/**
 * The authenticated session a request is bound to.
 *
 * ## Why the session is a value and not a lookup
 *
 * The session is captured once, for the lease the request belongs to, and the request
 * carries the captured token from then on. A request that asked the provider for the
 * current session at the moment it went out would be sent as whoever is signed in at
 * that moment — which, after an account switch, is not the account the lease was
 * minted for.
 *
 * So the session here is a value with two fields and no way to re-read the provider:
 * the owner it belongs to, and the token that speaks for it.
 *
 * @property ownerId the local owner the session belongs to.
 * @property accessToken the token the request carries.
 */
data class SyncSession(val ownerId: String, val accessToken: String) {
    init {
        require(ownerId.isNotBlank()) { "the session's owner must not be blank" }
        require(accessToken.isNotBlank()) { "the session's token must not be blank" }
    }
}

/**
 * The seam between a lease and the session that lease speaks for.
 *
 * ## What the seam is for
 *
 * The contract's lease is an opaque token: the engine carries it, and the consumer
 * decides whether it is still live. The transport therefore cannot know, from the
 * lease alone, whether the account behind it is still the account the device is
 * signed in as — and it must not find out by looking, because the answer it needs is
 * the answer to two questions at once: *is this lease still live* and *which session
 * belongs to it*.
 *
 * Answering them one after the other is the race this seam exists to close: the
 * account may switch between the two answers, and the request would then carry a
 * lease of one account and the credentials of another.
 *
 * So the seam answers one question: the session of this lease, or null when the
 * lease is stale. The implementation owns the atomicity — see the implementation's
 * own documentation for how it is achieved.
 */
interface SyncSessionSource {
    /**
     * The session that belongs to [lease], or null when the lease is stale.
     *
     * Null is not a failure: a lease of a scope that was deleted, recreated or
     * switched away from is stale, and a request that carries it must not go out.
     */
    suspend fun capture(lease: SyncScopeLease): SyncSession?
}

/**
 * The lease was stale: the request was not sent.
 *
 * The transport refuses to serve a request whose lease is stale rather than serving
 * it with a newer session. The engine turns the refusal into a delivery-unknown
 * outcome per patch, which is the honest answer: the request did not go out, and no
 * patch of it may be reported as delivered.
 */
class StaleScopeLeaseException(message: String) : Exception(message)
