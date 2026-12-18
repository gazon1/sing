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
import com.aallam.openai.api.http.Timeout
import com.aallam.openai.client.OpenAI
import com.aallam.openai.client.OpenAIConfig
import com.aallam.openai.client.OpenAIHost
import com.aallam.openai.client.RetryStrategy
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolCall
import com.singularity.todo.core.llm.contract.ToolDefinition
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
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
 *
 * ## How it owns its clients
 *
 * A client owns a connection pool and its threads, so the transport keeps a few and
 * closes the rest. Closing is a lease, not a moment: a client that falls out of the
 * cache while a request is still running on it is closed when that request is done,
 * never under it.
 */
class OpenAiCompletionPort private constructor(
    private val config: suspend () -> OpenAiConfig,
    /**
     * The HTTP engine the client speaks over.
     *
     * `null` means the engine the client picks for the platform. It is a parameter so
     * that the transport can be spoken to by a test without a network: the engine is the
     * only way out of the process, and a test that has to reach the internet to check a
     * header is a test that never runs.
     *
     * An engine that is passed in belongs to whoever passed it in. The transport closes
     * the clients it makes, and a client closes what the client owns — which, for an
     * engine it did not create, is nothing. The injector keeps the responsibility for
     * the engine it handed over.
     */
    private val engine: HttpClientEngine?,
    /** The client the transport talks over; the seam the lifecycle is watched through. */
    private val clientFactory: (OpenAIConfig) -> ChatClient,
    /** The limits of the network for the clients this transport owns. */
    private val timeout: Timeout = OpenAiTimeouts.completion,
) : CompletionPort {
    /**
     * The transport over the HTTP stack of the platform.
     *
     * [engine] is `null` in the app: the client then picks the engine of the platform
     * and closes it together with the client. It is a parameter so that the transport
     * can be spoken to by a test without a network.
     */
    constructor(
        config: suspend () -> OpenAiConfig,
        engine: HttpClientEngine? = null,
    ) : this(config, engine, { settings -> OpenAiChatClient(OpenAI(settings)) })

    /** The transport over a client the caller owns — the seam the tests watch. */
    internal constructor(
        config: suspend () -> OpenAiConfig,
        clientFactory: (OpenAIConfig) -> ChatClient,
    ) : this(config, null, clientFactory)

    /**
     * The transport over a given engine and given limits.
     *
     * The engine belongs to the caller, as everywhere else. The limits are given so
     * that a test can wait a second for a silence instead of a minute.
     */
    internal constructor(
        config: suspend () -> OpenAiConfig,
        engine: HttpClientEngine?,
        timeout: Timeout,
    ) : this(config, engine, { settings -> OpenAiChatClient(OpenAI(settings)) }, timeout)

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val clients = LinkedHashMap<ClientKey, ClientEntry>()

    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant {
        val lease = acquire()
        try {
            val response = lease.client.chatCompletion(request(messages, model, tools))
            val message = response.choices.firstOrNull()?.message
            return ChatMessage.Assistant(
                text = message?.content.orEmpty(),
                toolCalls = message?.toolCalls.orEmpty().mapNotNull { it.toToolCall() },
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: OpenAIException) {
            throw failure.toLlmFailure()
        } finally {
            lease.release()
        }
    }

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> =
        flow {
            val calls = mutableMapOf<Int, StreamedCall>()
            // The lease is held for the whole subscription: a stream that is still
            // running keeps its client alive, and a cancelled stream gives it back.
            val lease = acquire()
            try {
                lease.client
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
            } finally {
                lease.release()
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

    /**
     * Borrows the client for the configuration at hand, or makes one.
     *
     * The borrow is a lease. The client stays alive until the last operation that
     * borrowed it is done, even if it has fallen out of the cache in the meantime.
     */
    private suspend fun acquire(): Lease {
        val cfg = config()
        val key = ClientKey(baseUrl = cfg.baseUrl, apiKey = cfg.apiKey.value)
        val evicted = mutableListOf<ChatClient>()
        val lease =
            mutex.withLock {
                val entry = clients[key] ?: createEntry(cfg, key, evicted)
                entry.leases++
                Lease(entry)
            }
        evicted.forEach { closeQuietly(it) }
        return lease
    }

    /**
     * Puts a new client into the cache and makes room for it.
     *
     * A client owns a connection pool and its threads. Keeping the last few covers the
     * profiles and the settings a user cycles through, and dropping the rest keeps a
     * long session from accumulating them. A dropped client that is still serving a
     * request owes a close, and that close waits for the request.
     */
    private fun createEntry(
        cfg: OpenAiConfig,
        key: ClientKey,
        evicted: MutableList<ChatClient>,
    ): ClientEntry {
        val entry = ClientEntry(clientFactory(libraryConfig(cfg)))
        clients[key] = entry
        if (clients.size > MAX_CLIENTS) {
            val eldest = clients.entries.first()
            clients.remove(eldest.key)
            eldest.value.pendingClose = true
            eldest.value.closeIfUnused()?.let { evicted += it }
        }
        return entry
    }

    private fun libraryConfig(cfg: OpenAiConfig): OpenAIConfig =
        OpenAIConfig(
            token = cfg.apiKey.value,
            host = OpenAIHost(baseUrl = cfg.baseUrl.withTrailingSlash()),
            retry = RetryStrategy(maxRetries = 0),
            engine = engine,
            timeout = timeout,
        )

    /**
     * A client, borrowed for the length of one operation.
     *
     * The lease is what keeps an evicted client alive: the client is closed when the
     * last operation that borrowed it is done. The lease is given back exactly once,
     * whether the operation ended in an answer, in a failure or in a cancellation.
     */
    private inner class Lease(private val entry: ClientEntry) {
        private var released = false

        val client: ChatClient get() = entry.client

        suspend fun release() {
            // The lease must be given back even when the caller is already gone: the
            // client stays borrowed otherwise, and an evicted client that nobody gives
            // back is never closed. Only the bookkeeping is made uncancellable — the
            // request itself stays cancellable.
            val toClose =
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (released) return@withLock null
                        released = true
                        entry.leases--
                        entry.closeIfUnused()
                    }
                }
            toClose?.let { closeQuietly(it) }
        }
    }

    /** A client in the cache, and what is still borrowing it. */
    private class ClientEntry(val client: ChatClient) {
        /** How many operations are borrowing this client right now. */
        var leases: Int = 0

        /** The client has fallen out of the cache and owes a close. */
        var pendingClose: Boolean = false

        /** The client has been closed; it is never closed twice. */
        var closed: Boolean = false

        /**
         * The client to close now, if it is out of the cache and nobody is using it.
         *
         * Called under the lock, so the decision to close is made once, in one place.
         */
        fun closeIfUnused(): ChatClient? {
            if (!pendingClose || leases > 0 || closed) return null
            closed = true
            return client
        }
    }

    /**
     * Closes a client whose close failed.
     *
     * A client that does not close cleanly has nothing left to leak, and its failure
     * must not replace the failure of the request that brought us here.
     */
    private fun closeQuietly(client: ChatClient) {
        runCatchingCancellable { client.close() }
    }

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
            arguments = parseToolArguments(functionCall.function.arguments) { json.parseToJsonElement(it) },
        )
    }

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
