package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.auth.SupabaseConfig
import com.singularity.todo.core.error.AppError
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The remote procedure over the project's own HTTP client.
 *
 * ## What is at stake
 *
 * The request has to speak for the account the lease was minted for, and the only
 * thing that decides it is the bearer token on the wire. So the tests below read the
 * request the fake engine received - its address, its headers and its body - rather
 * than what the call returned.
 */
@Tag("fast")
class KtorSyncSessionRpcTest {
    @Test
    fun `the call carries the captured token and the project's key`() =
        runTest {
            var seen: HttpRequestData? = null
            val client =
                client { request ->
                    seen = request
                    respond(
                        content = """{"results":[]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }

            try {
                val body = rpc(client).call("sync_batch_apply", payload(), TOKEN)

                assertEquals("""{"results":[]}""", body)
                val request = seen!!
                assertEquals(HttpMethod.Post, request.method)
                assertEquals(
                    "https://project.supabase.co/rest/v1/rpc/sync_batch_apply",
                    request.url.toString(),
                )
                assertEquals(ANON_KEY, request.headers["apikey"])
                assertEquals("Bearer $TOKEN", request.headers[HttpHeaders.Authorization])
                // The content type travels with the body: Ktor writes the body's own
                // content type on the wire, so the body is where it has to be.
                val content = request.body as TextContent
                assertEquals(ContentType.Application.Json, content.contentType)
                assertTrue(content.text.contains("p_patches"))
            } finally {
                client.close()
            }
        }

    @Test
    fun `the token on the wire is the one the caller captured`() =
        runTest {
            var bearer: String? = null
            val client =
                client { request ->
                    bearer = request.headers[HttpHeaders.Authorization]
                    respond("")
                }

            try {
                rpc(client).call("sync_events_since", payload(), FIRST_TOKEN)
                assertEquals("Bearer $FIRST_TOKEN", bearer)

                rpc(client).call("sync_events_since", payload(), SECOND_TOKEN)
                assertEquals("Bearer $SECOND_TOKEN", bearer)
            } finally {
                client.close()
            }
        }

    @Test
    fun `a refused identity is an unauthorized error`() =
        runTest {
            val client = client { respond("""{"message":"bad token"}""", status = HttpStatusCode.Unauthorized) }

            try {
                val error =
                    assertFailsWith<AppError.Unauthorized> {
                        rpc(client).call("sync_batch_apply", payload(), TOKEN)
                    }
                assertEquals("sync.unauthorized", error.code)
            } finally {
                client.close()
            }
        }

    @Test
    fun `a refusal by the server is a rejected error`() =
        runTest {
            val client = client { respond("""{"message":"no"}""", status = HttpStatusCode.InternalServerError) }

            try {
                val error =
                    assertFailsWith<AppError.Rejected> {
                        rpc(client).call("sync_batch_apply", payload(), TOKEN)
                    }
                assertEquals("sync.rpc_failed", error.code)
            } finally {
                client.close()
            }
        }

    @Test
    fun `a request with no project to go to is not a transport failure`() =
        runTest {
            val client = client { respond("") }

            try {
                val error =
                    assertFailsWith<AppError.Validation> {
                        KtorSyncSessionRpc(project = { null }, httpClient = client)
                            .call("sync_batch_apply", payload(), TOKEN)
                    }
                assertEquals("sync.not_configured", error.code)
            } finally {
                client.close()
            }
        }

    // -- the fakes ----------------------------------------------------------

    private fun rpc(client: HttpClient) =
        KtorSyncSessionRpc(
            project = { SupabaseConfig(url = PROJECT_URL, anonKey = ANON_KEY) },
            httpClient = client,
        )

    private fun client(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient =
        HttpClient(MockEngine(handler))

    private fun payload() =
        buildJsonObject {
            putJsonArray("p_patches") {}
        }

    private companion object {
        const val PROJECT_URL: String = "https://project.supabase.co"
        const val ANON_KEY: String = "anon-key"
        const val TOKEN: String = "access-token-1"
        const val FIRST_TOKEN: String = "access-token-1"
        const val SECOND_TOKEN: String = "access-token-2"
    }
}
