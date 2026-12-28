package com.singularity.todo.core.sync.engine

import kotlinx.serialization.json.JsonObject

/**
 * A named remote procedure, called as a session that was captured earlier.
 *
 * ## Why this is not the application's existing RPC port
 *
 * The application's [com.singularity.todo.core.sync.SyncRpc] asks the client it holds
 * for the session, and the client holds the session the provider last published. That
 * is right for a request that belongs to "whoever is signed in now", and wrong for a
 * request that belongs to a lease: between the capture of the lease and the dispatch
 * of the request, the account may have switched, and the request would then carry
 * another account's credentials under the old lease.
 *
 * So this port takes the token as an argument. The caller passes the token it
 * captured, and the request carries that token and nothing else — there is no second
 * lookup of mutable global state between the capture and the dispatch.
 *
 * The port is deliberately the smallest thing that can carry the guarantee: a name, a
 * payload and a token in, the raw body out. Everything the vendor's client does with
 * those three things belongs to the implementation.
 */
interface SyncSessionRpc {
    /**
     * Calls [function] with [params] as [accessToken], and returns the raw body.
     *
     * The body is returned as it arrived: what the bytes mean is the caller's
     * decision, and a transport that decoded them would have two vocabularies.
     *
     * A failure throws, and what it throws is the implementation's own vocabulary:
     * the caller above turns a failure into an outcome, and it does not need to know
     * which vendor produced it.
     */
    suspend fun call(
        function: String,
        params: JsonObject,
        accessToken: String,
    ): String
}
