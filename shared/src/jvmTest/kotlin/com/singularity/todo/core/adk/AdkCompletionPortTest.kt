package com.singularity.todo.core.adk

import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.test.fakes.FakeSecureStorage
import com.singularity.todo.test.fakes.FakeSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * The app's own completion port: the question the model-powered tools ask, and the answer
 * they get back.
 *
 * ## Why this is not the runtime lane
 *
 * The port is one request with no tools and no rounds -- the agent's runtime is not needed
 * for it, and the app's contract says so. It used to be asserted from `AdkRuntimeTest`,
 * which started a whole agent to ask one question. The port is now asserted on its own.
 *
 * The transport is still ADK's and the endpoint is still a real socket: the route, the
 * stream flag and the order of the messages are the contract with the provider, and a fake
 * of the HTTP client would prove the fake.
 */
@Tag("fast")
class AdkCompletionPortTest {
    private val endpoint = FakeChatEndpoint()
    private val secure: SecureStoragePort = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "sk-test"))

    @AfterEach
    fun closeEndpoint() {
        endpoint.close()
    }

    /**
     * A question without tools is answered with the model's own words.
     *
     * The question reaches the model as it was asked -- the persona first, then the
     * question -- and it is not a stream: a question has one answer, and it does not end
     * with the tools of an agent's turn.
     */
    @Test
    fun `a question without tools is answered with the model's own words`() =
        runTest {
            endpoint.answer(
                """{"id":"1","object":"chat.completion","created":1,"model":"test-model",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"A short paragraph."},
                    "finish_reason":"stop"}]}""",
            )

            val answer = overTheWire { complete() }.text

            assertEquals("A short paragraph.", answer)
            val request = endpoint.received.single()
            assertEquals("/v1/chat/completions", request.path)
            assertFalse(request.stream, "a question is not a stream")
            val roles = request.messages.map { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull }
            assertEquals(listOf("system", "user"), roles, "the question did not reach the model as it was asked")
        }

    /**
     * The assistant's own messages are kept, and in their order.
     *
     * A conversation the port is given is a history: the answer of the model is part of it,
     * and a history that loses its order is a history the model reads backwards.
     */
    @Test
    fun `the assistant's own messages are kept, and in their order`() =
        runTest {
            endpoint.answer(
                """{"id":"1","object":"chat.completion","created":1,"model":"test-model",
                    "choices":[{"index":0,"message":{"role":"assistant","content":"An answer."},
                    "finish_reason":"stop"}]}""",
            )

            overTheWire {
                complete(
                    listOf(
                        ChatMessage.User("A first question."),
                        ChatMessage.Assistant("A first answer."),
                        ChatMessage.User("A second question."),
                    ),
                )
            }

            val request = endpoint.received.single()
            val roles = request.messages.map { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull }
            assertEquals(listOf("user", "assistant", "user"), roles, "the history reached the model out of order")
            val contents = request.messages.map { it.jsonObject["content"]?.jsonPrimitive?.contentOrNull }
            assertEquals(listOf("A first question.", "A first answer.", "A second question."), contents)
        }

    /**
     * A refusal is a failure of the kind the app acts on.
     *
     * The port names the refusal in the app's own terms, and the provider's own words do
     * not travel on with it: the message the caller sees is the app's.
     */
    @Test
    fun `a refusal is a failure of the kind the app acts on`() =
        runTest {
            endpoint.answer("""{"error":{"message":"Invalid 'Authorization' header or token."}}""", status = 401)

            val failure = assertFailsWith<LlmFailure> { overTheWire { complete() } }

            assertEquals(LlmFailure.Kind.UNAUTHORIZED, failure.kind)
            assertEquals(401, failure.status)
        }

    /** The port, over the provider of the app's own. */
    private suspend fun complete(
        messages: List<ChatMessage> =
            listOf(
                ChatMessage.System("You are a persona."),
                ChatMessage.User("A question."),
            ),
    ): ChatMessage.Assistant {
        val settings = FakeSettingsRepository()
        settings.setAiBaseUrl(endpoint.baseUrl)
        settings.setAiModel("test-model")
        return AdkCompletionPort(AdkProvider(secure, settings)).complete(
            messages = messages,
            model = ModelId(provider = "openai", model = "test-model"),
        )
    }

    /**
     * The call that speaks to the endpoint, on a real dispatcher.
     *
     * The transport's own timeout is a delay, and a test's virtual clock makes a delay of ten
     * minutes due at once: the request would be ended before the answer came back. On a real
     * dispatcher a timeout is a timeout, and the socket is a socket.
     */
    @Suppress("InjectDispatcher")
    private suspend fun <T> overTheWire(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }
}
