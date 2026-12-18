package com.singularity.todo.core.llm

import com.aallam.openai.api.http.Timeout
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * The silence of the endpoint, seen by the real transport.
 *
 * The other transport tests speak to a fake engine, which is the right way to see what
 * the transport *asks* for. It cannot show what the network *does*: only a real engine
 * against a real socket can say that an endpoint which stops answering ends the wait
 * instead of hanging it, and that the failure arrives as the failure the app acts on.
 *
 * The endpoint here is a socket on the loopback address that accepts the connection and
 * then says nothing. No outside network is involved: the server is in this process, and
 * the port it listens on is one the operating system gave it.
 *
 * The test is slow because it waits for a real timeout, and it is slow because it opens
 * a socket — the tag says which of the two it is.
 */
@Tag("slow")
@Tag("slow:platform")
class OpenAiSocketTimeoutIntegrationTest {
    private val messages =
        listOf(
            ChatMessage.System("You are an assistant."),
            ChatMessage.User("Mongrel did I say?"),
        )

    private val model = ModelId("openai", "gpt-4o-mini")

    @Test
    fun anEndpointThatSaysNothingEndsTheRequestWithATimeoutTheAppCanActOn() =
        runTest {
            SilentEndpoint().use { endpoint ->
                // The engine is made here and closed here: an engine that is handed
                // over belongs to whoever handed it over.
                val engine = CIO.create()
                try {
                    val port =
                        OpenAiCompletionPort(
                            config = {
                                OpenAiConfig(
                                    provider = LlmProvider.OPENAI,
                                    apiKey = ApiKey("test-key"),
                                    baseUrl = endpoint.baseUrl,
                                    defaultModelId = model.model,
                                )
                            },
                            engine = engine,
                            // The policy of the transport, with the silence shortened so
                            // that the test does not have to wait a minute for it.
                            timeout = Timeout(request = null, connect = 10.seconds, socket = 1.seconds),
                        )

                    val failure = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

                    assertEquals(
                        LlmFailure.Kind.NETWORK,
                        failure.kind,
                        "the silence of the endpoint did not arrive as a failure the app can act on",
                    )
                } finally {
                    // The engine belongs to whoever made it: the test closes it, the
                    // transport never does.
                    engine.close()
                }
            }
        }

    @Test
    fun theTransportStillServesAfterTheSilenceEndedTheRequest() =
        runTest {
            SilentEndpoint().use { endpoint ->
                val engine = CIO.create()
                try {
                    val port =
                        OpenAiCompletionPort(
                            config = {
                                OpenAiConfig(
                                    provider = LlmProvider.OPENAI,
                                    apiKey = ApiKey("test-key"),
                                    baseUrl = endpoint.baseUrl,
                                    defaultModelId = model.model,
                                )
                            },
                            engine = engine,
                            timeout = Timeout(request = null, connect = 10.seconds, socket = 1.seconds),
                        )

                    assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

                    // The client the timed-out request borrowed is back in the pool: the
                    // second request is served by it, and it times out the same way.
                    val second = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

                    assertEquals(LlmFailure.Kind.NETWORK, second.kind)
                } finally {
                    engine.close()
                }
            }
        }

    /**
     * An endpoint that accepts the connection and then says nothing.
     *
     * The request is read, so the client can finish sending it; the answer is never
     * written, so the client waits for the silence to end — which is what the socket
     * limit of the transport is for.
     */
    private class SilentEndpoint : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val connections = CopyOnWriteArrayList<Socket>()

        init {
            Thread(::acceptConnections, "silent-endpoint").apply {
                isDaemon = true
                start()
            }
        }

        /** The address the client is pointed at. */
        val baseUrl: String get() = "http://${server.inetAddress.hostAddress}:${server.localPort}/v1"

        // The socket is closed while the server waits for a connection, and the wait
        // ends in an exception that says exactly that. The exception is the answer to
        // "are we done yet", not a failure worth reporting.
        @Suppress("SwallowedException")
        private fun acceptConnections() {
            try {
                while (!server.isClosed) {
                    val connection = server.accept()
                    connections += connection
                    connection.getInputStream().read(ByteArray(1024))
                }
            } catch (closed: IOException) {
                // The server was closed while it waited for a connection: the test is over.
            }
        }

        override fun close() {
            server.close()
            connections.forEach { connection -> runCatching { connection.close() } }
        }
    }
}
