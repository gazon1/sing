package com.singularity.todo.core.llm

import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The transport, spoken to by a fake endpoint.
 *
 * The model transport is the one part of the AI stack that talks to the outside world,
 * and the outside world is where the assumptions live: that the base URL is the one the
 * user entered, that the key is sent as a bearer token, that the fragments of a streamed
 * tool call join up into one call, and that a provider which refuses the request says
 * so in a way the app can act on.
 *
 * Every test here runs against a fake HTTP engine: no network, no credentials, no bill.
 */
@Tag("fast")
class OpenAiCompletionPortTest {
    private val baseUrl = "https://models.example.test/v1"
    private val apiKey = "test-key"

    private fun config() =
        OpenAiConfig(
            provider = LlmProvider.OPENAI,
            apiKey = ApiKey(apiKey),
            baseUrl = baseUrl,
            defaultModelId = "gpt-4o-mini",
        )

    /** The requests the transport made, for the test to look at. */
    private class RecordedRequests {
        val requests = mutableListOf<HttpRequestData>()

        val last: HttpRequestData get() = requests.last()

        val lastBody: JsonObject
            get() = Json.parseToJsonElement((last.body as TextContent).text).jsonObject
    }

    private fun port(
        recorded: RecordedRequests = RecordedRequests(),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): OpenAiCompletionPort =
        OpenAiCompletionPort(
            config = { config() },
            engine =
                MockEngine { request ->
                    recorded.requests += request
                    handler(request)
                },
        )

    private fun MockRequestHandleScope.jsonResponse(body: String) =
        respond(
            content = body,
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )

    private fun MockRequestHandleScope.errorResponse(
        status: HttpStatusCode,
        body: String,
    ) = respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun MockRequestHandleScope.sseResponse(vararg events: String) =
        respond(
            content = events.joinToString("\n\n") + "\n\n",
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
        )

    private val messages =
        listOf(
            ChatMessage.System("You are an assistant."),
            ChatMessage.User("What did I say?"),
        )

    private val model = ModelId("openai", "gpt-4o-mini")

    private val emptyAnswer = """{"id":"c1","created":1,"model":"gpt-4o-mini","choices":[]}"""

    @Test
    fun theRequestGoesToTheConfiguredBaseUrlWithTheKeyAsABearerToken() =
        runTest {
            val recorded = RecordedRequests()
            val port = port(recorded) { jsonResponse(emptyAnswer) }

            port.complete(messages, model, emptyList())

            val request = recorded.last
            assertTrue(
                request.url.toString().startsWith("$baseUrl/chat/completions"),
                "the request went to ${request.url}, not to the configured base URL",
            )
            assertEquals("Bearer $apiKey", request.headers[HttpHeaders.Authorization])
            assertEquals("gpt-4o-mini", recorded.lastBody["model"]?.jsonPrimitive?.content)
        }

    @Test
    fun theConversationReachesTheProviderInTheShapeItExpects() =
        runTest {
            val recorded = RecordedRequests()
            val port = port(recorded) { jsonResponse(emptyAnswer) }

            port.complete(messages, model, emptyList())

            val sent = recorded.lastBody["messages"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "user"), sent.map { it["role"]!!.jsonPrimitive.content })
            assertEquals("You are an assistant.", sent[0]["content"]!!.jsonPrimitive.content)
            assertEquals("What did I say?", sent[1]["content"]!!.jsonPrimitive.content)
        }

    @Test
    fun theToolsTheModelMayCallAreOfferedWithTheirSchema() =
        runTest {
            val recorded = RecordedRequests()
            val port = port(recorded) { jsonResponse(emptyAnswer) }

            port.complete(
                messages,
                model,
                listOf(
                    ToolDefinition(
                        "echo",
                        "Echoes the value.",
                        """{"type":"object","properties":{"value":{"type":"string"}}}""",
                    ),
                ),
            )

            val tool =
                recorded.lastBody["tools"]!!
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("function", tool["type"]!!.jsonPrimitive.content)
            val function = tool["function"]!!.jsonObject
            assertEquals("echo", function["name"]!!.jsonPrimitive.content)
            assertEquals("Echoes the value.", function["description"]!!.jsonPrimitive.content)
            assertEquals(
                "string",
                function["parameters"]!!
                    .jsonObject["properties"]!!
                    .jsonObject["value"]!!
                    .jsonObject["type"]!!
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun theAnswerAndItsToolCallsComeBackWhole() =
        runTest {
            val port =
                port {
                    jsonResponse(
                        """{"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"message":{"role":"assistant","content":"You said hello.","tool_calls":[{"id":"call-1","type":"function","function":{"name":"echo","arguments":"{\"value\":\"hello\"}"}}]}}]}""",
                    )
                }

            val answer = port.complete(messages, model, emptyList())

            assertEquals("You said hello.", answer.text)
            val call = answer.toolCalls.single()
            assertEquals("call-1", call.id)
            assertEquals("echo", call.name)
            assertEquals("""{"value":"hello"}""", call.arguments.toString())
        }

    @Test
    fun theFragmentsOfAStreamedAnswerArriveInOrderAndOnce() =
        runTest {
            val port =
                port {
                    sseResponse(
                        """data: {"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"role":"assistant","content":"You said "}}]}""",
                        """data: {"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"content":"hello."}}]}""",
                        "data: [DONE]",
                    )
                }

            val frames = port.stream(messages, model, emptyList()).toList()

            assertEquals(
                listOf(ModelStreamFrame.TextDelta("You said "), ModelStreamFrame.TextDelta("hello.")),
                frames,
            )
        }

    @Test
    fun theFragmentsOfAStreamedToolCallJoinUpIntoOneCall() =
        runTest {
            val port =
                port {
                    sseResponse(
                        """data: {"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call-1","type":"function","function":{"name":"echo","arguments":"{\"value\":"}}]}}]}""",
                        """data: {"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"hello\"}"}}]}}]}""",
                        "data: [DONE]",
                    )
                }

            val frames = port.stream(messages, model, emptyList()).toList()

            val call = frames.filterIsInstance<ModelStreamFrame.ToolCallComplete>().single()
            assertEquals("call-1", call.id)
            assertEquals("echo", call.name)
            assertEquals("""{"value":"hello"}""", call.arguments)
        }

    @Test
    fun aProviderThatRefusesTheKeySaysSoInAWayTheAppCanActOn() =
        runTest {
            val port =
                port {
                    errorResponse(
                        HttpStatusCode.Unauthorized,
                        """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}""",
                    )
                }

            val failure = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

            assertEquals(LlmFailure.Kind.UNAUTHORIZED, failure.kind)
            assertTrue(
                !failure.message.contains(apiKey) && !failure.message.contains("Incorrect API key"),
                "the failure carries neither the key nor the provider's text: ${failure.message}",
            )
        }

    @Test
    fun anAnswerThatCannotBeReadIsATypedFailureAndNotACrash() =
        runTest {
            val port = port { jsonResponse("{ this is not json") }

            val failure = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

            assertTrue(failure.message.isNotBlank(), "the failure says something: ${failure.message}")
            assertTrue(
                !failure.message.contains("this is not json"),
                "the failure does not carry the provider's body: ${failure.message}",
            )
        }

    @Test
    fun aCancelledStreamEndsAsACancellationAndNotAsAFailure() =
        runTest {
            val port = port { awaitCancellation() }
            var seen: Throwable? = null

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        port.stream(messages, model, emptyList()).toList()
                    } catch (cancellation: CancellationException) {
                        seen = cancellation
                        throw cancellation
                    }
                }
            job.cancelAndJoin()

            assertTrue(
                seen is CancellationException,
                "the cancellation reached the caller as a cancellation, not as a failure: $seen",
            )
        }
}
