package com.singularity.todo.core.llm

import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.FunctionCall
import com.aallam.openai.api.chat.assistantMessage
import com.aallam.openai.api.chat.function
import com.aallam.openai.api.chat.systemMessage
import com.aallam.openai.api.chat.toolMessage
import com.aallam.openai.api.chat.userMessage
import com.aallam.openai.api.core.Parameters
import com.aallam.openai.api.exception.OpenAIException
import com.aallam.openai.client.OpenAI
import com.aallam.openai.client.OpenAIConfig
import com.aallam.openai.client.OpenAIHost
import com.aallam.openai.client.RetryStrategy
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolCall
import com.singularity.todo.core.llm.contract.ToolDefinition
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import com.aallam.openai.api.chat.Tool as OpenAiTool
import com.aallam.openai.api.chat.ToolCall as OpenAiToolCall
import com.aallam.openai.api.chat.ToolId as OpenAiToolId
import com.aallam.openai.api.model.ModelId as OpenAiModelId

/**
 * The app model transport: an OpenAI-compatible endpoint, spoken to with the
 * OpenAI Kotlin client.
 *
 * ## Where the configuration comes from
 *
 * [config] is resolved per call, not once at construction. The API key belongs to the
 * active profile, the base URL and the model belong to the settings, and both can
 * change while the app runs; a transport that captured them at startup would keep
 * talking to the profile the user has left.
 *
 * ## What it does not do
 *
 * It does not retry. A retried stream would repeat the text the reader already saw,
 * and a retried request is a second billable request; a caller that wants another
 * answer asks for one.
 */
class OpenAiCompletionPort(
    private val config: suspend () -> OpenAiConfig,
    /**
     * The HTTP engine the client speaks over.
     *
     * `null` means the engine the client picks for the platform. It is a parameter so
     * that the transport can be spoken to by a test without a network: the engine is the
     * only way out of the process, and a test that has to reach the internet to check a
     * header is a test that never runs.
     */
    private val engine: HttpClientEngine? = null,
) : CompletionPort {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val clients = LinkedHashMap<ClientKey, OpenAI>()

    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant =
        try {
            val response = client().chatCompletion(request(messages, model, tools))
            val message = response.choices.firstOrNull()?.message
            ChatMessage.Assistant(
                text = message?.content.orEmpty(),
                toolCalls = message?.toolCalls.orEmpty().mapNotNull { it.toToolCall() },
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenAIException) {
            throw failure.toLlmFailure()
        }

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> =
        flow {
            val calls = mutableMapOf<Int, StreamedCall>()
            try {
                client()
                    .chatCompletions(request(messages, model, tools))
                    .collect { chunk ->
                        val delta = chunk.choices.firstOrNull()?.delta
                        delta
                            ?.content
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { emit(ModelStreamFrame.TextDelta(it)) }
                        delta?.toolCalls?.forEach { part ->
                            val call = calls.getOrPut(part.index) { StreamedCall(part.index) }
                            part.id?.let { call.id = it.id }
                            part.function?.nameOrNull?.let { call.name += it }
                            part.function?.argumentsOrNull?.let { call.arguments += it }
                        }
                    }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: OpenAIException) {
                throw failure.toLlmFailure()
            }
            // The tool calls of a round arrive in fragments; the round is over when the
            // stream is, so the calls are handed over whole.
            calls.values.sortedBy { it.index }.forEach { call ->
                emit(ModelStreamFrame.ToolCallComplete(call.id, call.name, call.arguments))
            }
        }

    private fun request(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatCompletionRequest =
        ChatCompletionRequest(
            model = OpenAiModelId(model.model),
            messages = messages.map { it.toOpenAi() },
            tools = tools.map { it.toOpenAiTool() }.takeIf { it.isNotEmpty() },
        )

    private suspend fun client(): OpenAI {
        val cfg = config()
        val key = ClientKey(baseUrl = cfg.baseUrl, apiKey = cfg.apiKey.value)
        return mutex.withLock {
            clients[key]?.let { return it }
            val client = createClient(cfg)
            clients[key] = client
            // A client owns a connection pool and its threads. Keeping the last few
            // covers the profiles and the settings a user cycles through, and dropping
            // the rest keeps a long session from accumulating them.
            if (clients.size > MAX_CLIENTS) {
                clients.entries.firstOrNull()?.let { eldest ->
                    clients.remove(eldest.key)
                    eldest.value.close()
                }
            }
            client
        }
    }

    private fun createClient(cfg: OpenAiConfig): OpenAI =
        OpenAI(
            OpenAIConfig(
                token = cfg.apiKey.value,
                host = OpenAIHost(baseUrl = cfg.baseUrl.withTrailingSlash()),
                retry = RetryStrategy(maxRetries = 0),
                engine = engine,
            ),
        )

    private fun ChatMessage.toOpenAi(): com.aallam.openai.api.chat.ChatMessage =
        when (this) {
            is ChatMessage.System -> {
                systemMessage { content = this@toOpenAi.content }
            }

            is ChatMessage.User -> {
                userMessage { content = this@toOpenAi.content }
            }

            is ChatMessage.Assistant -> {
                assistantMessage {
                    content = this@toOpenAi.text
                    toolCalls =
                        this@toOpenAi
                            .toolCalls
                            .map { call ->
                                function {
                                    id = OpenAiToolId(call.id)
                                    function =
                                        FunctionCall(
                                            nameOrNull = call.name,
                                            argumentsOrNull = call.arguments.toString(),
                                        )
                                }
                            }.takeIf { it.isNotEmpty() }
                }
            }

            is ChatMessage.ToolResult -> {
                toolMessage {
                    content = this@toOpenAi.content
                    toolCallId = OpenAiToolId(this@toOpenAi.callId)
                }
            }
        }

    private fun ToolDefinition.toOpenAiTool(): OpenAiTool =
        OpenAiTool.function(
            name = name,
            description = description,
            parameters = Parameters(json.parseToJsonElement(parametersJsonSchema)),
        )

    private fun OpenAiToolCall.toToolCall(): ToolCall? {
        val functionCall = this as? OpenAiToolCall.Function ?: return null
        return ToolCall(
            id = functionCall.id.id,
            name = functionCall.function.name,
            arguments = functionCall.function.arguments.toJsonElement(),
        )
    }

    private fun String.toJsonElement(): JsonElement =
        runCatching { json.parseToJsonElement(this) }.getOrDefault(JsonNull)

    /** One tool call, assembled from the fragments the stream delivered. */
    private class StreamedCall(val index: Int) {
        var id: String? = null
        var name: String = ""
        var arguments: String = ""
    }

    /** What makes one client different from another: where it points and who it is. */
    private data class ClientKey(val baseUrl: String, val apiKey: String)

    private companion object {
        const val MAX_CLIENTS = 4
    }
}
