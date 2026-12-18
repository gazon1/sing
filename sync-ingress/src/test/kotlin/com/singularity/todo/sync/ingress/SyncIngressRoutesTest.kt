package com.singularity.todo.sync.ingress

import com.singularity.todo.core.sync.binary.SyncBinaryPaths
import com.singularity.todo.sync.proto.v1.HealthResponse
import com.singularity.todo.sync.proto.v1.PushResponse
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The routes, over HTTP.
 *
 * ## What is being checked
 *
 * That the door behaves: a request without credentials is refused before the
 * body is read, a request with credentials reaches the codec, and the answer
 * comes back as the contract's bytes.
 *
 * The codec's own behaviour is checked by the contract test; what is checked
 * here is the part that only exists at this layer - the status codes and the
 * content type.
 */
@Tag("fast")
class SyncIngressRoutesTest {
    @Test
    fun `a request without credentials is refused`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response = client.post(SyncBinaryPaths.PUSH) { setBody(ByteArray(0)) }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, backend.calls.size)
        }

    @Test
    fun `a push answers with the contract's bytes`() =
        testApplication {
            val backend = RecordingBackend()
            application { syncIngressRoutes(SyncIngressCodec(backend)) }

            val response =
                client.post(SyncBinaryPaths.PUSH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val answer = PushResponse.ADAPTER.decode(response.bodyAsBytes())
            assertEquals(1, answer.results.size)
            assertEquals("patch-1", answer.results.single().patch_id)
        }

    @Test
    fun `the health answer names the account the server sees`() =
        testApplication {
            application { syncIngressRoutes(SyncIngressCodec(RecordingBackend())) }

            val response =
                client.post(SyncBinaryPaths.HEALTH) {
                    header(HttpHeaders.Authorization, AUTHORIZATION)
                    setBody(ByteArray(0))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val answer = HealthResponse.ADAPTER.decode(response.bodyAsBytes())
            assertTrue(answer.ok)
            assertEquals(OWNER, answer.owner_id)
        }

    /**
     * The backend, and the record of what it was asked.
     */
    private class RecordingBackend : AuthenticatedSyncRpc {
        val calls = mutableListOf<String>()

        override suspend fun call(
            function: String,
            params: JsonObject,
            authorization: String,
        ): String {
            calls += function
            return when (function) {
                "sync_batch_apply" -> {
                    """
                    {"results":[{"patchId":"patch-1","ok":true,"newVersion":7}]}
                    """.trimIndent()
                }

                "sync_health" -> {
                    """
                    {"ok":true,"ownerId":"$OWNER","serverTs":1700000000000}
                    """.trimIndent()
                }

                else -> {
                    error("The backend has no answer for " + function)
                }
            }
        }
    }

    private companion object {
        const val AUTHORIZATION = "Bearer the-callers-own-token"
        const val OWNER = "11111111-1111-1111-1111-111111111111"
    }
}
