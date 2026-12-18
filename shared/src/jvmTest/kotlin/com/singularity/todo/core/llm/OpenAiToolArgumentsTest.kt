package com.singularity.todo.core.llm

import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The arguments of a tool call, as the provider wrote them.
 *
 * A provider that sends arguments which are not JSON has made a mistake, and the
 * transport says so with bad arguments instead of falling over. A fatal error is not a
 * provider's mistake, and it has to reach the code that can deal with it.
 */
@Tag("fast")
class OpenAiToolArgumentsTest {
    private val messages =
        listOf(
            ChatMessage.System("You are an assistant."),
            ChatMessage.User("Mongrel did I say?"),
        )

    private val model = ModelId("openai", "gpt-4o-mini")

    private fun port(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        OpenAiCompletionPort(
            config = {
                OpenAiConfig(
                    provider = LlmProvider.OPENAI,
                    apiKey = ApiKey("test-key"),
                    baseUrl = "https://models.example.test/v1",
                    defaultModelId = model.model,
                )
            },
            engine = MockEngine { request -> handler(request) },
        )

    @Test
    fun argumentsThatAreNotJsonAreBadArgumentsAndNotACrash() =
        runTest {
            val port =
                port {
                    respond(
                        content =
                            """{"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call-1","type":"function","function":{"name":"echo","arguments":"{\"value\":"}}]}}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

            val answer = port.complete(messages, model, emptyList())

            val call = answer.toolCalls.single()
            assertEquals("call-1", call.id)
            assertTrue(
                call.arguments is JsonNull,
                "the arguments that are not JSON were not reported as bad arguments: ${call.arguments}",
            )
        }

    @Test
    fun aFatalErrorWhileReadingTheArgumentsIsNotTurnedIntoBadArguments() {
        val fatal = LinkageError("the runtime is in trouble")

        assertFailsWith<LinkageError> {
            parseToolArguments("{\"value\":\"hello\"}") { throw fatal }
        }
    }
}
