package com.singularity.todo.sync.ingress

import kotlinx.serialization.json.JsonObject

/**
 * A Postgres function, called AS THE CALLER.
 *
 * ## Why the credentials travel with the call
 *
 * The legacy transport reaches the database through PostgREST, and PostgREST
 * turns the caller's JWT into `auth.uid()`. Everything the database decides
 * about the caller follows from that one fact: which rows the caller may
 * see, whose documents a write lands in, and whether the function is allowed
 * to run at all.
 *
 * So the ingress does not authenticate anybody and does not decide who the
 * caller is. It forwards the caller's own `Authorization` header, unchanged,
 * and the database does the rest. An ingress that held a service-role key
 * would be a component that can read and write every account's data without
 * asking - and the request would carry no proof of who was asking.
 *
 * ## Why the header and not a user id
 *
 * A user id is a claim, and a claim is something the caller can write. The
 * header is a credential, and a credential is something the caller cannot
 * forge without the server's key. So the port takes the header and never an
 * owner id: there is no parameter here that a caller could point at another
 * account.
 */
interface AuthenticatedSyncRpc {
    /**
     * Calls the Postgres function [function] with [params], as the holder of
     * [authorization], and returns the raw JSON answer.
     *
     * Throws whatever the transport throws; the caller turns a failure into
     * an HTTP status.
     */
    suspend fun call(
        function: String,
        params: JsonObject,
        authorization: String,
    ): String
}

