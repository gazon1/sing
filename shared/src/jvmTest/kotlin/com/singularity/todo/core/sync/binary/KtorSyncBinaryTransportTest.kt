package com.singularity.todo.core.sync.binary

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The binary transport over HTTP.
 *
 * ## What is being checked
 *
 * Three things the transport promises and nothing else can prove:
 *
 *   1. the address and the token are READ AT THE MOMENT OF THE REQUEST, so a
 *      project that is reconfigured while the app runs talks to the new
 *      ingress with the new session - never to the old one;
 *   2. a signed-out session sends NO credentials, rather than an empty bearer
 *      that looks authenticated and is not;
 *   3. a project without an ingress sends nothing at all.
 */
@Tag("fast")
class KtorSyncBinaryTransportTest {
    @Test
    fun `the address and the token are read at the moment of the request`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            var address = "https://first.example.com"
            var token = "first-token"
            val transport =
                KtorSyncBinaryTransport(
                    baseUrl = { address },
                    httpClient = client,
                    accessToken = { token },
                )

            transport.post(SyncBinaryPaths.PUSH, ByteArray(0))

            assertEquals("https://first.example.com/sync/v1/push", requests.single().url.toString())
            assertEquals("Bearer first-token", requests.single().headers[HttpHeaders.Authorization])

            // The project is reconfigured while the app is running: the next
            // request must go to the new place with the new session.
            address = "https://second.example.com"
            token = "second-token"

            transport.post(SyncBinaryPaths.PUSH, ByteArray(0))

            assertEquals(2, requests.size)
            assertEquals("https://second.example.com/sync/v1/push", requests[1].url.toString())
            assertEquals("Bearer second-token", requests[1].headers[HttpHeaders.Authorization])

            client.close()
        }

    @Test
    fun `a signed-out session sends no credentials at all`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            val transport =
                KtorSyncBinaryTransport(
                    baseUrl = { "https://ingress.example.com" },
                    httpClient = client,
                    accessToken = { null },
                )

            transport.post(SyncBinaryPaths.PUSH, ByteArray(0))

            assertNull(
                requests.single().headers[HttpHeaders.Authorization],
                "a session with no token must not send a fake credential",
            )

            client.close()
        }

    @Test
    fun `a project without an ingress sends nothing`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            val transport =
                KtorSyncBinaryTransport(
                    baseUrl = { null },
                    httpClient = client,
                    accessToken = { "token" },
                )

            assertFailsWith<IllegalStateException> {
                transport.post(SyncBinaryPaths.PUSH, ByteArray(0))
            }
            assertEquals(0, requests.size, "there is nowhere to send the bytes, so none were sent")

            client.close()
        }

    @Test
    fun `an address that would carry the token in the open sends nothing`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            var tokenWasAskedFor = false
            val transport =
                KtorSyncBinaryTransport(
                    baseUrl = { "http://ingress.example.com" },
                    httpClient = client,
                    accessToken = {
                        tokenWasAskedFor = true
                        "the-session-token"
                    },
                )

            assertFailsWith<IllegalStateException> {
                transport.post(SyncBinaryPaths.PUSH, ByteArray(0))
            }

            assertEquals(0, requests.size, "the token must not be sent in the open")
            assertFalse(tokenWasAskedFor, "the token must not even be read for an address that cannot hold it")

            client.close()
        }

    @Test
    fun `a loopback address over plain HTTP is allowed`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            val transport =
                KtorSyncBinaryTransport(
                    baseUrl = { "http://localhost:8080" },
                    httpClient = client,
                    accessToken = { "the-session-token" },
                )

            transport.post(SyncBinaryPaths.PUSH, ByteArray(0))

            assertEquals("http://localhost:8080/sync/v1/push", requests.single().url.toString())
            assertEquals("Bearer the-session-token", requests.single().headers[HttpHeaders.Authorization])

            client.close()
        }

    @Test
    fun `an address that carries a query sends nothing`() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val client = HttpClient(recordingEngine(requests))
            var tokenWasAskedFor = false
            val transport =
                KtorSyncBinaryTransport(
                    // The transport appends the path to the address, so an
                    // address that already carries a query would send the
                    // request to `/sync/v1/push?token=x` - not to the
                    // endpoint at all.
                    baseUrl = { "https://ingress.example.com?token=x" },
                    httpClient = client,
                    accessToken = {
                        tokenWasAskedFor = true
                        "the-session-token"
                    },
                )

            assertFailsWith<IllegalStateException> {
                transport.post(SyncBinaryPaths.PUSH, ByteArray(0))
            }

            assertEquals(0, requests.size, "nothing may be sent to an address that is not an endpoint")
            assertFalse(tokenWasAskedFor, "the token must not be read for an address that cannot hold it")

            client.close()
        }

    /** The engine that records what it was asked and answers with nothing. */
    private fun recordingEngine(requests: MutableList<HttpRequestData>): MockEngine =
        MockEngine { request ->
            requests += request
            respond(
                content = ByteArray(0),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/x-protobuf"),
            )
        }
}
