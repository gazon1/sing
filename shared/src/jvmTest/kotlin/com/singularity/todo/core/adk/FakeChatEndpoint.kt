package com.singularity.todo.core.adk

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A local Chat Completions endpoint, spoken to by the ADK transport.
 *
 * The endpoint is the only way out of the process, and a test that has to reach the internet to
 * check a header is a test that never runs. So the endpoint is here: a real HTTP server on a
 * real port, answering on the route the transport speaks — which is also what proves that the
 * route, the bearer header and the streamed body are what the transport says they are.
 *
 * The answers are scripted: a test says what the model says, and the test reads what the
 * transport sent.
 */
internal class FakeChatEndpoint : AutoCloseable {
    /** One request the endpoint received. */
    internal class Received(val path: String, val headers: Map<String, List<String>>, val body: String) {
        private val parsed: JsonObject by lazy { Json.parseToJsonElement(body).jsonObject }

        /** The model the request asked for. */
        val model: String? get() = parsed["model"]?.jsonPrimitive?.contentOrNull

        /** The tools the request offered, or null when it offered none. */
        val tools: JsonArray? get() = parsed["tools"]?.jsonArray

        /** The conversation the request carried. */
        val messages: JsonArray get() = parsed["messages"]?.jsonArray ?: JsonArray(emptyList())

        /** Whether the request asked for a stream. */
        val stream: Boolean get() = parsed["stream"]?.jsonPrimitive?.booleanOrNull ?: false

        /** The bearer token the request carried, or null when it carried none. */
        val authorization: String?
            get() =
                headers.entries
                    .firstOrNull { it.key.equals("Authorization", ignoreCase = true) }
                    ?.value
                    ?.singleOrNull()

        /** The names of the tools the request offered. */
        fun toolNames(): List<String> =
            tools.orEmpty().map { tool ->
                tool.jsonObject["function"]
                    ?.jsonObject
                    ?.get("name")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    .orEmpty()
            }
    }

    /** One scripted answer. */
    private class Reply(
        val body: String,
        val status: Int,
        val stream: Boolean,
        val disconnectAfter: CountDownLatch? = null,
        val retryAfter: String? = null,
        val sent: CompletableDeferred<Unit>? = null,
        val beforeResponse: () -> Unit = {},
        val peerClosed: CompletableDeferred<Unit>? = null,
    )

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val script = ArrayDeque<Reply>()

    /** The requests the endpoint received, in the order they arrived. */
    val received: MutableList<Received> = CopyOnWriteArrayList()

    init {
        server.createContext("/") { exchange -> answer(exchange) }
        server.executor =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable).also { it.isDaemon = true }
            }
        server.start()
    }

    /** The base URL of the endpoint: the transport appends `/chat/completions` to it. */
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/v1"

    /**
     * The answer of a request that is not a stream.
     *
     * [times] is how many requests the answer serves: the transport retries a rate-limited or
     * failed request, and a scripted answer that ran out would let the next attempt through
     * to the default one.
     */
    fun answer(
        body: String,
        status: Int = 200,
        times: Int = 1,
        retryAfter: String? = null,
        sent: CompletableDeferred<Unit>? = null,
        beforeResponse: () -> Unit = {},
    ) {
        repeat(times) {
            script.addLast(
                Reply(
                    body,
                    status,
                    stream = false,
                    retryAfter = retryAfter,
                    sent = sent,
                    beforeResponse = beforeResponse,
                ),
            )
        }
    }

    /** The chunks of a streamed answer, each one a Chat Completions chunk. */
    fun stream(vararg chunks: String) {
        val body = chunks.joinToString(separator = "") { "data: $it\n\n" } + "data: [DONE]\n\n"
        script.addLast(Reply(body, 200, stream = true))
    }

    /** Sends a chunk, then closes the connection before the declared body is complete. */
    fun truncatedStream(
        chunk: String,
        disconnectAfter: CountDownLatch,
    ) {
        script.addLast(Reply("data: $chunk\n\n", 200, stream = true, disconnectAfter = disconnectAfter))
    }

    /** Keep a response open until the test cancels it, then observe the socket write failure. */
    fun streamUntilCancelled(
        chunk: String,
        afterCancellation: CountDownLatch,
        peerClosed: CompletableDeferred<Unit>,
    ) {
        script.addLast(
            Reply("data: $chunk\n\n", 200, stream = true, disconnectAfter = afterCancellation, peerClosed = peerClosed),
        )
    }

    /** The chunks of a streamed answer that answers with text. */
    fun streamText(vararg texts: String) {
        stream(*texts.map { textChunk(it) }.toTypedArray())
    }

    /** The chunk of a streamed answer that carries text. */
    fun textChunk(text: String): String =
        """{"id":"1","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[{"index":0,"delta":{"content":${quote(
            text,
        )}},"finish_reason":null}]}"""

    /** The chunk of a streamed answer that asks for a tool. */
    fun toolChunk(
        id: String,
        name: String,
        arguments: String,
    ): String =
        """{"id":"1","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":${quote(
            arguments,
        )}}}]},"finish_reason":"tool_calls"}]}"""

    private fun answer(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().decodeToString()
        received += Received(exchange.requestURI.path, exchange.requestHeaders.toMap(), body)
        val reply =
            synchronized(script) { script.removeFirstOrNull() }
                ?: Reply(defaultAnswer(), 200, stream = false)
        val bytes = reply.body.toByteArray()
        exchange.responseHeaders.add(
            "Content-Type",
            if (reply.stream) "text/event-stream" else "application/json",
        )
        reply.retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
        val length =
            if (reply.peerClosed != null) 0L else bytes.size.toLong() + if (reply.disconnectAfter != null) 100L else 0L
        try {
            reply.beforeResponse()
            exchange.sendResponseHeaders(reply.status, length)
            exchange.responseBody.use { output ->
                output.write(bytes)
                output.flush()
                reply.disconnectAfter?.await(10, TimeUnit.SECONDS)
                reply.peerClosed?.let { closed ->
                    // More than a socket buffer, so a live peer must either read the bytes or
                    // block this writer. Only a failed write proves that the peer disconnected.
                    val probe = ByteArray(64 * 1024)
                    try {
                        repeat(128) {
                            output.write(probe)
                            output.flush()
                        }
                    } catch (_: IOException) {
                        closed.complete(Unit)
                    }
                }
            }
        } finally {
            exchange.close()
            reply.sent?.complete(Unit)
        }
    }

    private fun defaultAnswer(): String = DEFAULT_ANSWER

    override fun close() {
        server.stop(0)
    }
}

/** The answer a request that nothing was scripted for receives. */
private const val DEFAULT_ANSWER =
    """{"id":"1","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"done"},"finish_reason":"stop"}]}"""

/** A JSON string literal, quotes and all. */
private fun quote(text: String): String = JsonPrimitive(text).toString()
