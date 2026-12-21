package com.singularity.todo.sync.ingress

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonObject

/**
 * [AuthenticatedSyncRpc] over PostgREST.
 *
 * ## What it forwards, and what it does not
 *
 * The caller's `Authorization` header goes to PostgREST VERBATIM - the same
 * string, byte for byte. PostgREST turns it into the database's session role,
 * and the database's `auth.uid()` is then the caller. Nothing about the
 * identity is read, parsed, re-signed or re-issued here.
 *
 * The `apikey` header is the project's anon key, and it says only "this
 * request came through the project's gateway". PostgREST reads the ROLE from
 * the `Authorization` header, so the anon key does not widen anything: the
 * database's grants still decide what the caller's role may run, and the
 * caller's role is the one the JWT names.
 *
 * ## What is NOT here
 *
 * A service-role key. With one, the ingress could call the functions as
 * `service_role`, which bypasses the row-level policies entirely - and
 * "the ingress is trusted" is not a property a database can check. The
 * service role stays where it is: in the places that already need it.
 *
 * ## Why the arguments are JSON
 *
 * Because the arguments are the SAME arguments the JSON transport sends. The
 * Protobuf request was decoded into the protocol's own model, and that model
 * was turned into JSON by the shared builder. So the database reads one
 * request shape on both wires, and the merge, the idempotency cache and the
 * policies see exactly what they saw before the binary transport existed.
 */
class PostgrestAuthenticatedSyncRpc(
    private val restUrl: String,
    private val anonKey: String,
    private val httpClient: HttpClient,
) : AuthenticatedSyncRpc {
    override suspend fun call(
        function: String,
        params: JsonObject,
        authorization: String,
    ): String {
        val response =
            httpClient.post(restUrl.trimEnd('/') + "/rpc/" + function) {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, authorization)
                header("apikey", anonKey)
                setBody(params.toString())
            }
        if (response.status.value !in 200..299) {
            throw SyncIngressFailure.of(
                status = response.status.value,
                // The status says what the backend refused; the code says the
                // refusal happened, and nothing about the inside of the
                // database goes out with it.
                code = SyncIngressCode.BACKEND_REFUSED,
            )
        }
        return response.body()
    }
}
