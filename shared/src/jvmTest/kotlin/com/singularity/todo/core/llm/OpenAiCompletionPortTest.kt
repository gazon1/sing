package com.singularity.todo.core.llm

import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionChunk
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.exception.OpenAITimeoutException
import com.aallam.openai.client.OpenAIConfig
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.aallam.openai.api.model.ModelId as OpenAiModelId

/** An answer with nothing in it: the lifecycle tests care about the client, not the text. */
private fun emptyCompletion(): ChatCompletion =
    ChatCompletion(
        id = "c1",
        created = 1,
        model = OpenAiModelId("gpt-4o-mini"),
        choices = emptyList(),
    )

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

    @Test
    fun aCancelledRequestEndsAsACancellationAndNotAsAFailure() =
        runTest {
            // The transport has limits on the network now, and a limit that expires
            // is a failure of the request. A cancellation is not that: the caller
            // called the request off, and it has to hear that it was called off.
            val port = port { awaitCancellation() }
            var seen: Throwable? = null

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        port.complete(messages, model, emptyList())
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

    // ─── The lifecycle of a client ────────────────────────────────────────────
    //
    // The transport keeps a few clients and closes the rest. Closing is a lease and
    // not a moment: a client that falls out of the cache while a request is still
    // running on it must not be closed under that request.

    /** A client the test can watch and steer. */
    private class WatchedClient(
        private val answer: suspend () -> ChatCompletion,
        private val chunks: () -> Flow<ChatCompletionChunk>,
    ) : ChatClient {
        /** How often the client was closed. */
        var closes = 0

        override suspend fun chatCompletion(request: ChatCompletionRequest): ChatCompletion = answer()

        override fun chatCompletions(request: ChatCompletionRequest): Flow<ChatCompletionChunk> = chunks()

        override fun close() {
            closes++
        }
    }

    /**
     * The clients the transport made, in the order it made them.
     *
     * The transport resolves the configuration per request, so the client a profile
     * gets is the one the test steers by the profile's key.
     */
    private class WatchedClients(
        private val answerFor: (String) -> suspend () -> ChatCompletion = { { emptyCompletion() } },
        private val streamFor: (String) -> () -> Flow<ChatCompletionChunk> = { { emptyFlow() } },
    ) : (OpenAIConfig) -> ChatClient {
        val made = mutableListOf<WatchedClient>()

        override fun invoke(config: OpenAIConfig): ChatClient {
            val client = WatchedClient(answerFor(config.token), streamFor(config.token))
            made += client
            return client
        }
    }

    /** The configuration the transport resolves, as the user changes it. */
    private inner class Profiles(current: OpenAiConfig) {
        var current: OpenAiConfig = current

        fun switchTo(key: String) {
            current = configFor(key)
        }
    }

    /** An engine that remembers whether it was closed. */
    private class CloseWatchingEngine(private val delegate: MockEngine) : HttpClientEngine by delegate {
        var closes = 0

        override fun close() {
            closes++
            delegate.close()
        }
    }

    private fun configFor(key: String) =
        OpenAiConfig(
            provider = LlmProvider.OPENAI,
            apiKey = ApiKey(key),
            baseUrl = baseUrl,
            defaultModelId = "gpt-4o-mini",
        )

    @Test
    fun aRequestThatIsRunningIsNotCutShortByTheEvictionOfItsClient() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val running = CompletableDeferred<Unit>()
            val clients =
                WatchedClients(answerFor = { key ->
                    if (key == "key-1") {
                        {
                            running.complete(Unit)
                            gate.await()
                            emptyCompletion()
                        }
                    } else {
                        { emptyCompletion() }
                    }
                })
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val answer = async { port.complete(messages, model, emptyList()) }
            running.await()

            // Four more profiles push the running request's client out of the cache.
            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }

            assertEquals(
                0,
                clients.made.first().closes,
                "the client of a running request was closed under it",
            )

            gate.complete(Unit)
            answer.await()

            assertEquals(
                1,
                clients.made.first().closes,
                "the evicted client was not closed after its last request",
            )
        }

    @Test
    fun anEvictedClientThatNobodyIsUsingIsClosedAtOnce() =
        runTest {
            val clients = WatchedClients()
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            repeat(5) { index ->
                profiles.switchTo("key-${index + 1}")
                port.complete(messages, model, emptyList())
            }

            assertEquals(1, clients.made.first().closes, "the evicted client was not closed")
        }

    @Test
    fun aClientSharedBySeveralRequestsIsClosedAfterTheLastOfThem() =
        runTest {
            val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
            val bothRunning = CompletableDeferred<Unit>()
            val started = AtomicInteger(0)
            val clients =
                WatchedClients(answerFor = { key ->
                    if (key == "key-1") {
                        {
                            val index = started.getAndIncrement()
                            if (index == 1) bothRunning.complete(Unit)
                            gates[index].await()
                            emptyCompletion()
                        }
                    } else {
                        { emptyCompletion() }
                    }
                })
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val first = async { port.complete(messages, model, emptyList()) }
            val second = async { port.complete(messages, model, emptyList()) }
            bothRunning.await()

            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }
            assertEquals(0, clients.made.first().closes, "the client of two running requests was closed under them")

            gates[0].complete(Unit)
            first.await()
            assertEquals(
                0,
                clients.made.first().closes,
                "the client was closed while a second request was still running on it",
            )

            gates[1].complete(Unit)
            second.await()
            assertEquals(1, clients.made.first().closes, "the client was not closed after its last request")
        }

    @Test
    fun aCancelledStreamGivesItsClientBack() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val subscribed = CompletableDeferred<Unit>()
            val clients =
                WatchedClients(
                    streamFor = { key ->
                        if (key == "key-1") {
                            {
                                subscribed.complete(Unit)
                                flow { gate.await() }
                            }
                        } else {
                            { emptyFlow() }
                        }
                    },
                )
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    port.stream(messages, model, emptyList()).toList()
                }
            subscribed.await()

            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }
            assertEquals(0, clients.made.first().closes, "the client of a running stream was closed under it")

            job.cancelAndJoin()

            assertEquals(
                1,
                clients.made.first().closes,
                "the cancelled stream kept its client borrowed",
            )
        }

    @Test
    fun aStreamThatEndsGivesItsClientBack() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val subscribed = CompletableDeferred<Unit>()
            val clients =
                WatchedClients(
                    streamFor = { key ->
                        if (key == "key-1") {
                            {
                                subscribed.complete(Unit)
                                flow { gate.await() }
                            }
                        } else {
                            { emptyFlow() }
                        }
                    },
                )
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    port.stream(messages, model, emptyList()).toList()
                }
            subscribed.await()

            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }
            assertEquals(0, clients.made.first().closes, "the client of a running stream was closed under it")

            gate.complete(Unit)
            job.join()

            assertEquals(1, clients.made.first().closes, "the ended stream kept its client borrowed")
        }

    @Test
    fun aRequestThatFailsGivesItsClientBack() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val running = CompletableDeferred<Unit>()
            val clients =
                WatchedClients(answerFor = { key ->
                    if (key == "key-1") {
                        {
                            running.complete(Unit)
                            gate.await()
                            error("the endpoint went away")
                        }
                    } else {
                        { emptyCompletion() }
                    }
                })
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val failures = mutableListOf<Throwable>()
            val request =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        port.complete(messages, model, emptyList())
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (failure: IllegalStateException) {
                        failures += failure
                    }
                }
            running.await()

            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }
            assertEquals(0, clients.made.first().closes, "the client of a running request was closed under it")

            gate.complete(Unit)
            request.join()

            assertEquals(1, failures.size, "the request did not fail the way the test expects")
            assertEquals(1, clients.made.first().closes, "the failed request kept its client borrowed")
        }

    @Test
    fun anEvictedClientIsNotHandedToANewRequest() =
        runTest {
            val clients = WatchedClients()
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            repeat(5) { index ->
                profiles.switchTo("key-${index + 1}")
                port.complete(messages, model, emptyList())
            }
            val evicted = clients.made.first()

            profiles.switchTo("key-1")
            port.complete(messages, model, emptyList())

            assertEquals(6, clients.made.size, "the evicted client was handed to a new request")
            assertEquals(1, evicted.closes, "the evicted client was not closed exactly once")
        }

    @Test
    fun closingAClientLeavesTheEngineThatTheTestOwnsAlone() =
        runTest {
            val engine = CloseWatchingEngine(MockEngine { jsonResponse(emptyAnswer) })
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, engine = engine)

            repeat(5) { index ->
                profiles.switchTo("key-${index + 1}")
                port.complete(messages, model, emptyList())
            }

            assertEquals(0, engine.closes, "the engine the test owns was closed together with a client")
            port.complete(messages, model, emptyList())
        }

    // ─── The lease of a cancelled request ─────────────────────────────────────
    //
    // Giving the lease back is bookkeeping, not work: it must happen even when the
    // caller is already gone. A lease that stays borrowed keeps a client that has
    // fallen out of the cache alive for the rest of the session.

    @Test
    fun aCancelledRequestGivesItsClientBackEvenWhileTheLockIsHeld() =
        runTest {
            // The requests run on their own threads: one of them parks inside the
            // factory, and the transport's lock is held for as long as it parks.
            Executors.newFixedThreadPool(4).asCoroutineDispatcher().use { dispatcher ->
                val factoryEntered = CompletableDeferred<Unit>()
                val factoryMayLeave = CountDownLatch(1)
                val requestStarted = CompletableDeferred<Unit>()
                val requestCancelled = CompletableDeferred<Unit>()
                val made = mutableListOf<WatchedClient>()

                val factory: (OpenAIConfig) -> ChatClient = { cfg ->
                    if (cfg.token == "key-2") {
                        // A client is made while the transport holds its lock. This one
                        // parks there, so the lock is busy while the cancelled request
                        // tries to give its lease back.
                        factoryEntered.complete(Unit)
                        factoryMayLeave.await()
                    }
                    WatchedClient(
                        answer = {
                            if (cfg.token == "key-1") {
                                requestStarted.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    requestCancelled.complete(Unit)
                                }
                            } else {
                                emptyCompletion()
                            }
                        },
                        chunks = { emptyFlow() },
                    ).also { made += it }
                }

                val profiles = Profiles(configFor("key-1"))
                val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = factory)

                val first = launch(dispatcher) { port.complete(messages, model, emptyList()) }
                requestStarted.await()

                profiles.switchTo("key-2")
                val second = launch(dispatcher) { port.complete(messages, model, emptyList()) }
                factoryEntered.await()

                first.cancel()
                requestCancelled.await()

                // The cancelled request cannot be finished while the lock is held: its
                // lease is given back under the lock, and the cancellation must not take
                // that wait with it.
                val finishedWhileTheLockWasHeld =
                    withContext(dispatcher) {
                        withTimeoutOrNull(LOCK_WAIT_MILLIS) { first.join() } != null
                    }

                factoryMayLeave.countDown()
                second.join()
                first.join()

                assertFalse(
                    finishedWhileTheLockWasHeld,
                    "the cancelled request gave its lease back while the lock was held: " +
                        "the cancellation took the wait for the lock with it",
                )

                // And the client of the cancelled request is closed once it falls out of
                // the cache — which is only possible if the lease was given back.
                repeat(4) { index ->
                    profiles.switchTo("key-${index + 3}")
                    port.complete(messages, model, emptyList())
                }

                assertEquals(
                    1,
                    made.first().closes,
                    "the client of the cancelled request kept its lease and was never closed",
                )
            }
        }

    // ─── The limits of the transport's own clients ─────────────────────────────
    //
    // The transport owns its clients, so the limits of the network are its own
    // decision: the SDK's default of thirty seconds of silence is not a policy
    // anybody here wrote down.

    /** The limits the request carried to the endpoint. */
    private fun HttpRequestData.limits(): HttpTimeoutConfig? = getCapabilityOrNull(HttpTimeoutCapability)

    @Test
    fun theCompletionRequestCarriesTheLimitsOfTheTransport() =
        runTest {
            val recorded = RecordedRequests()
            val port = port(recorded) { jsonResponse(emptyAnswer) }

            port.complete(messages, model, emptyList())

            val limits = recorded.last.limits()
            assertNotNull(limits, "the request reached the endpoint without the limits of the transport")
            assertEquals(10_000L, limits.connectTimeoutMillis, "the connect limit of the transport was lost")
            assertEquals(60_000L, limits.socketTimeoutMillis, "the limit on the silence of the endpoint was lost")
            assertNull(
                limits.requestTimeoutMillis,
                "the transport put a deadline on the whole answer: a streamed answer may run for minutes",
            )
        }

    @Test
    fun theStreamedAnswerCarriesTheLimitsOfTheTransport() =
        runTest {
            val recorded = RecordedRequests()
            val port =
                port(recorded) {
                    sseResponse(
                        """data: {"id":"c1","created":1,"model":"gpt-4o-mini","choices":[{"index":0,"delta":{"content":"hi"}}]}""",
                        "data: [DONE]",
                    )
                }

            port.stream(messages, model, emptyList()).toList()

            val limits = recorded.last.limits()
            assertNotNull(limits, "the stream reached the endpoint without the limits of the transport")
            assertEquals(10_000L, limits.connectTimeoutMillis, "the connect limit of the transport was lost")
            assertEquals(60_000L, limits.socketTimeoutMillis, "the limit on the silence of the endpoint was lost")
            assertNull(
                limits.requestTimeoutMillis,
                "the transport put a deadline on the whole stream: a streamed answer may run for minutes",
            )
        }

    @Test
    fun aTimeoutIsAFailureTheAppCanActOn() =
        runTest {
            val port = port { throw SocketTimeoutException("the endpoint went quiet") }

            val failure = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }

            assertEquals(LlmFailure.Kind.NETWORK, failure.kind)
        }

    @Test
    fun aTimeoutDoesNotKeepTheClientBorrowed() =
        runTest {
            val clients =
                WatchedClients(answerFor = { key ->
                    if (key == "key-1") {
                        { throw OpenAITimeoutException(SocketTimeoutException("the endpoint went quiet")) }
                    } else {
                        { emptyCompletion() }
                    }
                })
            val profiles = Profiles(configFor("key-1"))
            val port = OpenAiCompletionPort(config = { profiles.current }, clientFactory = clients)

            val failure = assertFailsWith<LlmFailure> { port.complete(messages, model, emptyList()) }
            assertEquals(LlmFailure.Kind.NETWORK, failure.kind)

            repeat(4) { index ->
                profiles.switchTo("key-${index + 2}")
                port.complete(messages, model, emptyList())
            }

            assertEquals(
                1,
                clients.made.first().closes,
                "the client of a timed-out request kept its lease and was never closed",
            )
        }

    private companion object {
        /** How long the test waits to see whether a cancelled request can be finished. */
        const val LOCK_WAIT_MILLIS = 500L
    }
}
