package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.auth.SupabaseConfig
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.classifyTransportFailure
import com.singularity.todo.core.error.transportError
import com.singularity.todo.core.network.createHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonObject

/**
 * The remote procedure, called as a session that was captured earlier.
 *
 * ## Why this speaks HTTP itself instead of the Supabase client
 *
 * The Supabase client authenticates every request with the session its auth plugin
 * holds *at the moment the request is made*. That is the right answer for a request
 * that belongs to "whoever is signed in now", and the wrong one for a request that
 * belongs to a lease: between the capture of the lease and the dispatch of the
 * request the account may have switched, and the request would then carry another
 * account's credentials under the old lease.
 *
 * The client's RPC API has no per-call token - the bearer header is applied by the
 * API layer, from the plugin's mutable session, and the request builder's own
 * headers are appended to a request that already carries it. So the client cannot
 * bind a request to an immutable session, and this class is the API boundary that
 * had to change: the wire is spoken over the project's own HTTP client, where the
 * bearer token is a header this class writes and nobody else can overwrite.
 *
 * The wire is the same wire: `POST {project}/rest/v1/rpc/{function}`, the JSON body
 * is the RPC's parameters, and the answer is the raw body. The RPC names and the
 * payload builders are the application's own, so the two sync paths cannot drift
 * into two dialects of the same protocol.
 *
 * ## Why the project is asked for at the moment of the request
 *
 * The project is the user's to supply, and a user may point the app at another
 * project while it is running. The address is therefore read per request, the same
 * way the binary ingress address is, and a request that finds no project is a
 * request that does not go out.
 *
 * @param project the project to talk to, read at the moment of the request.
 * @param httpClient the client the request goes out on.
 */
class KtorSyncSessionRpc(
    private val project: suspend () -> SupabaseConfig?,
    private val httpClient: HttpClient = createHttpClient(),
) : SyncSessionRpc {
    override suspend fun call(
        function: String,
        params: JsonObject,
        accessToken: String,
    ): String {
        val config =
            project()
                ?: throw AppError.Validation(
                    "No Supabase project is configured, so $function cannot be called.",
                    code = NOT_CONFIGURED_CODE,
                )
        val response =
            httpClient.post(endpoint(config, function)) {
                header(API_KEY_HEADER, config.anonKey)
                // The captured token, and nothing else. The request carries the
                // account the lease speaks for, whatever became current meanwhile.
                header(HttpHeaders.Authorization, "Bearer $accessToken")
                // The content type travels with the body: Ktor writes the body's own
                // content type on the wire and drops a header that only the request
                // builder carried, so a JSON body has to be JSON in the body.
                setBody(TextContent(params.toString(), ContentType.Application.Json))
            }
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) throw failure(function, response.status.value, body)
        return body
    }

    /** The address of the remote procedure. */
    private fun endpoint(
        config: SupabaseConfig,
        function: String,
    ): String = config.url.trimEnd('/') + "/rest/v1/rpc/" + function

    /**
     * The answer that was not a success, in the project's own vocabulary.
     *
     * The status code is what tells the four failures apart, and the classifier is
     * the one the rest of the application uses: a refused identity, a function that
     * is not there, a refusal by the server, and a call that never arrived. The
     * server's own words travel in the message, because they are what a person
     * pastes into a report.
     */
    private fun failure(
        function: String,
        status: Int,
        body: String,
    ): AppError {
        val failure = classifyTransportFailure(statusCode = status, serverCode = null, answered = true)
        return transportError(
            area = AREA,
            failure = failure,
            message = "$function failed with HTTP $status: ${body.take(BODY_EXCERPT)}",
            rejectedCode = REJECTED_CODE,
        )
    }

    private companion object {
        /** The area the sync errors are reported under. */
        const val AREA: String = "sync"

        /** The code the server's own refusals are reported under. */
        const val REJECTED_CODE: String = "sync.rpc_failed"

        /** The code a request that has no project to go to is reported under. */
        const val NOT_CONFIGURED_CODE: String = "sync.not_configured"

        /** The header PostgREST reads the project's key from. */
        const val API_KEY_HEADER: String = "apikey"

        /** How much of the server's answer travels in the message. */
        const val BODY_EXCERPT: Int = 300
    }
}
