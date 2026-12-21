package com.singularity.todo.core.sync.binary

import com.singularity.todo.core.sync.SyncIngressAddress
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType

/**
 * The Protobuf transport over HTTP.
 *
 * ## The identity is read, not passed
 *
 * [accessToken] is a function, and it is asked for the token AT THE MOMENT
 * the request is made. A transport that took a token as a constructor
 * argument would hold one token for its whole life, and the session's token
 * is rotated - so the transport would keep sending a token the server has
 * stopped accepting, and every request would fail with a 401 that says
 * nothing about why. Asking at the moment of the request means the transport
 * sends whatever the session holds now.
 *
 * ## Why the token is optional
 *
 * A signed-out session has no token, and the honest thing to send then is no
 * `Authorization` header at all: the server will refuse, and the refusal is
 * the answer. Sending an empty bearer would be a request that looks
 * authenticated and is not.
 *
 * ## What the transport does NOT do
 *
 * It does not retry. A failed push leaves the outbox row queued, and the
 * engine's next cycle finds it; a retry here would send the same patch twice
 * without the engine knowing, and the idempotency cache would answer the
 * second one - which is correct, but it is the server's answer and the
 * client should be the one deciding to ask again.
 */
class KtorSyncBinaryTransport(
    /**
     * The address of the ingress, asked for at the moment of the request.
     *
     * A function rather than a value, for the same reason the token is one: the
     * address belongs to the project's configuration, and a project can be
     * reconfigured while the app is running. A transport that captured the
     * address once would keep talking to a service that is no longer there.
     *
     * Null means the project has no ingress: the honest answer then is that
     * there is nowhere to send the bytes, and the transport says so instead of
     * building a URL out of nothing.
     */
    private val baseUrl: suspend () -> String?,
    private val httpClient: HttpClient,
    private val accessToken: suspend () -> String?,
) : SyncBinaryTransport {
    override suspend fun post(
        path: String,
        body: ByteArray,
    ): SyncBinaryResponse {
        val base =
            baseUrl()?.trim()?.takeIf { it.isNotEmpty() }
                ?: error(
                    "The sync ingress is not configured: this project has no binary wire to send bytes to.",
                )
        // The address is checked HERE, immediately before the request, and not
        // only where it was configured: the address in the store may be older
        // than this build, and a request that carries the user's bearer token
        // in the open is not a request this transport may make. An address
        // that fails the check stops the exchange here - before the token is
        // read, and before a byte leaves the device.
        SyncIngressAddress.refusal(base)?.let { refusal ->
            error("The sync ingress address is not usable: $refusal.")
        }
        val token = accessToken()
        val response =
            httpClient.post(base.trimEnd('/') + "/" + path) {
                contentType(PROTOBUF)
                setBody(body)
                if (token != null) {
                    header(HttpHeaders.Authorization, "Bearer " + token)
                }
            }
        return SyncBinaryResponse(
            status = response.status.value,
            body = response.body(),
        )
    }

    private companion object {
        /**
         * The content type of a Protobuf body.
         *
         * `application/x-protobuf` and not `application/protobuf`: the
         * first is what the Google Protobuf documentation names, and it is
         * what the ingress and the client therefore agree on.
         */
        val PROTOBUF: ContentType = ContentType.parse("application/x-protobuf")
    }
}
