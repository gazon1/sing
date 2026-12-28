package com.singularity.todo.core.adk

import com.singularity.todo.core.llm.LlmFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
 * The catalogue of models an endpoint offers: what it asks, what it filters out, and how it
 * reports a refusal.
 *
 * ## Why this is a unit test
 *
 * The catalogue is the app's own adapter around one HTTP request -- `GET {baseUrl}/models` --
 * and the whole of it is app-owned: the route it builds, the bearer it sends, the models it
 * keeps, and the kind it reports a refusal as. None of that needs an agent, a runner, a model
 * or a socket.
 *
 * It used to be asserted from `AdkRuntimeTest`, which meant the whole runtime was started to
 * learn what the parser does with a body. The parser is now asserted here, on its own.
 *
 * The HTTP transport is the one boundary that is not the app's, and it is a double here -- the
 * same double the repo uses for every other HTTP contract (see
 * `KtorSyncBinaryTransportTest`). What the real transport puts on the wire is owned by the
 * integration lane (`AdkRuntimeTest`): that a request of this shape reaches the provider and
 * that the provider's answer reaches the app.
 */
@Tag("fast")
class AdkModelCatalogTest {
    /**
     * The catalogue asks the endpoint for its models, and offers the chat-capable ones.
     *
     * An endpoint that advertises its routes is telling the app which of its models speak
     * the chat route; a model that does not speak it would fail the first turn the user
     * spends on it. A model that advertises nothing is offered -- the metadata is optional.
     */
    @Test
    fun `the catalogue offers the models that speak the chat route`() =
        runTest {
            val engine =
                answering(
                    """{"data":[{"id":"messages-only","supported_endpoints":["/messages"]},
                        {"id":"chat-only","supported_endpoints":["/chat/completions"]},
                        {"id":"both","supported_endpoints":["/messages","/chat/completions"]},
                        {"id":"legacy"}]}""",
                )

            val models = withCatalog(engine) { it.list("https://provider.test/v1", "sk-test") }

            assertEquals(listOf("chat-only", "both", "legacy"), models)
            val request = engine.requestHistory.single()
            assertEquals("https://provider.test/v1/models", request.url.toString())
            assertEquals("Bearer sk-test", request.headers["Authorization"])
        }

    /**
     * A model without a key is asked for without a bearer.
     *
     * A blank key means the app has no key for this endpoint; sending `Bearer ` would be a
     * credential that is not one.
     */
    @Test
    fun `a blank key is asked for without a bearer`() =
        runTest {
            val engine = answering("""{"data":[{"id":"only"}]}""")

            val models = withCatalog(engine) { it.list("https://provider.test/v1", "  ") }

            assertEquals(listOf("only"), models)
            assertNull(engine.requestHistory.single().headers["Authorization"])
        }

    /**
     * A malformed answer is not a crash, and not a model either.
     *
     * A provider that answers with something the app cannot read has offered no models: the
     * settings screen shows an empty list, and the app does not fall over.
     */
    @Test
    fun `a malformed answer is not a crash, and not a model either`() =
        runTest {
            val engine =
                answering(
                    """{"models":[{"id":{}},{"name":"valid"},{"id":null},{"id":""},
                        {"id":"bad-route","supported_endpoints":"/messages"},42]}""",
                )

            val models = withCatalog(engine) { it.list("https://provider.test/v1", "sk-test") }

            assertEquals(listOf("valid"), models)

            val broken = answering("not json")
            assertEquals(emptyList(), withCatalog(broken) { it.list("https://provider.test/v1", "sk-test") })

            val noArray = answering("""{"data":{}}""")
            assertEquals(emptyList(), withCatalog(noArray) { it.list("https://provider.test/v1", "sk-test") })
        }

    /**
     * A refusal is reported as the kind the app acts on, and the provider's own words do not
     * escape into the log.
     *
     * The status code is what the app decides on; the body of the refusal is the provider's,
     * and it may carry the key or anything else the provider felt like saying.
     */
    @Test
    fun `a refusal is reported as the kind the app acts on, and the provider's words do not escape`() =
        runTest {
            for ((status, kind) in mapOf(
                401 to LlmFailure.Kind.UNAUTHORIZED,
                403 to LlmFailure.Kind.UNAUTHORIZED,
                429 to LlmFailure.Kind.RATE_LIMITED,
                503 to LlmFailure.Kind.PROVIDER,
            )) {
                val engine = answering("""{"error":{"code":"sk-test"}}""", status = status)

                val failure =
                    assertFailsWith<LlmFailure> {
                        withCatalog(engine) { it.list("https://provider.test/v1", "sk-test") }
                    }

                assertEquals(kind, failure.kind)
                assertEquals(status, failure.status)
                assertFalse("sk-test" in failure.stackTraceToString())
            }
        }

    /** The catalogue, over a client of the engine, for as long as the block needs it. */
    private suspend fun <T> withCatalog(
        engine: MockEngine,
        block: suspend (AdkModelCatalog) -> T,
    ): T = HttpClient(engine).use { client -> block(AdkModelCatalog(client)) }

    /** The engine that records what it was asked and answers with the scripted body. */
    private fun answering(
        body: String,
        status: Int = 200,
    ): MockEngine =
        MockEngine { request ->
            respond(
                content = body,
                status = HttpStatusCode.fromValue(status),
                headers = headersOf("Content-Type", "application/json"),
            )
        }
}
