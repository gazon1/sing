package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.config.RemoteConfigSnapshot
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.LlmProvider
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.SettingsModelResolver
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.answer
import com.singularity.todo.core.llm.contract.AgentSession
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.security.ProfileAwareSecureStorage
import com.singularity.todo.core.security.SecureStoragePort
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeSecureStorage
import com.singularity.todo.test.fakes.FakeSettingsRepository
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agent runtime, spoken to by a local Chat Completions endpoint.
 *
 * The runtime is ADK's: the run loop, the tool-call sequencing, the streaming and the
 * cancellation are ADK's own. What this test watches is the seam — the endpoint the transport
 * talks to, what the transport sends, what the app's events say — because that is where the
 * app's own behaviour lives now.
 *
 * The behaviours of this seam are many — the events, the tools, the retries, the failures
 * and the cancellation — and they share the same fixtures: splitting them over several
 * classes would scatter those fixtures to satisfy a line count.
 */
@Tag("fast")
@Suppress("LargeClass")
class AdkRuntimeTest {
    /** A tool the model may call: it records what it was called with. */
    private class RecordingTool(
        override val name: String = "echo_task",
        override val description: String = "Echoes the text it is given.",
        private val answer: suspend (String) -> String = { "echoed: $it" },
    ) : AppTool {
        override val definition: ToolDefinition =
            ToolDefinition(
                name = name,
                description = description,
                parametersJsonSchema =
                    """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            )

        val calls = mutableListOf<String>()

        override suspend fun execute(arguments: JsonElement): String {
            val text =
                arguments.jsonObject["text"]
                    ?.jsonPrimitive
                    ?.contentOrNull
                    .orEmpty()
            calls += text
            return answer(text)
        }
    }

    /** A tool that fails: the runtime catches the failure and words it for the model. */
    private class FailingTool : AppTool {
        override val name: String = "echo_task"
        override val description: String = "Echoes the text it is given."
        override val definition: ToolDefinition =
            ToolDefinition(
                name = name,
                description = description,
                parametersJsonSchema =
                    """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            )

        override suspend fun execute(arguments: JsonElement): String = error("the tool is broken")
    }

    private val endpoint = FakeChatEndpoint()
    private val secure = FakeSecureStorage(mutableMapOf(OpenAiConfig.KEY_OPENAI to "sk-test"))

    private val remoteConfig =
        object : RemoteConfigPort {
            private val snapshot = MutableStateFlow(RemoteConfigSnapshot.defaults())

            override suspend fun snapshot(): RemoteConfigSnapshot = snapshot.value

            override suspend fun refresh(): Result<RemoteConfigSnapshot> = Result.success(snapshot.value)

            override fun observe() = snapshot
        }

    /** Switches a tool off, the way the remote configuration does. */
    private fun switchToolOff(name: String) {
        remoteConfig.observe().value = remoteConfig.observe().value.copy(mcpToolFlags = mapOf(name to false))
    }

    private val catalog =
        object : ModelCatalogPort {
            override suspend fun list(
                baseUrl: String,
                apiKey: String,
            ): List<String> = emptyList()
        }

    @AfterEach
    fun closeEndpoint() {
        endpoint.close()
    }

    /** The settings the user made: the endpoint of the test, and the model of the test. */
    private suspend fun settings(): FakeSettingsRepository {
        val repository = FakeSettingsRepository()
        repository.setAiBaseUrl(endpoint.baseUrl)
        repository.setAiModel("test-model")
        return repository
    }

    private fun textGen(
        tools: List<AppTool> = emptyList(),
        settings: FakeSettingsRepository,
        sessions: AdkSessionService = AdkSessionService(),
        storage: SecureStoragePort = secure,
        agentErrorSink: (AgentErrorDiagnostic) -> Unit = AgentTurnDiagnostics.defaultSink,
    ): AdkTextGen =
        AdkTextGen(
            modelCatalog = catalog,
            provider = AdkProvider(storage, settings),
            settings = settings,
            remoteConfigPort = remoteConfig,
            sessions = sessions,
            allTools = tools,
            agentErrorSink = agentErrorSink,
        )

    /**
     * The call that speaks to the endpoint, on a real dispatcher.
     *
     * The transport's own timeout is a delay, and a test's virtual clock makes a delay of ten
     * minutes due at once: the request would be ended before the answer came back. On a real
     * dispatcher a timeout is a timeout, and the socket is a socket. That is why the dispatcher
     * is injected here and not taken from the test's scope.
     */
    @Suppress("InjectDispatcher")
    private suspend fun <T> overTheWire(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    @Test
    fun `the request reaches the configured endpoint with the configured model and key`() =
        runTest {
            val settings = settings()
            endpoint.streamText("Hello.")

            overTheWire { textGen(settings = settings).streamChat("Hi").toList() }

            val request = endpoint.received.single()
            assertEquals("/v1/chat/completions", request.path, "the transport spoke to another route")
            assertEquals("test-model", request.model, "the request carried another model")
            assertEquals("Bearer sk-test", request.authorization, "the request carried another key")
            assertTrue(request.stream, "the turn did not ask for a stream")
        }

    @Test
    fun `the answer arrives as it arrives`() =
        runTest {
            val settings = settings()
            endpoint.streamText("Hello", ", world.")

            val events = overTheWire { textGen(settings = settings).streamChat("Hi").toList() }

            val text = events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text }
            assertEquals("Hello, world.", text)
            assertEquals(1, events.count { it is AgentEvent.TurnCompleted }, "the turn must complete exactly once")
        }

    @Test
    fun `a tool the model asks for is declared, called and answered`() =
        runTest {
            val tool = RecordingTool()
            val settings = settings()
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("I have echoed it.")

            val events =
                overTheWire {
                    textGen(tools = listOf(tool), settings = settings)
                        .streamChat("Echo hi")
                        .toList()
                }

            assertEquals(listOf("hi"), tool.calls, "the tool was not called with the arguments the model sent")
            assertEquals(
                listOf(tool.name),
                endpoint.received.first().toolNames(),
                "the tool was not offered to the model",
            )

            val updates = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals("call-1", updates.first().id, "the tool call lost its id")
            assertEquals(ToolCallStatus.RUNNING, updates.first().status)
            assertEquals(ToolCallStatus.COMPLETED, updates.last().status, "the tool call was never completed")

            // The result of the tool goes back to the model, in the app's own vocabulary.
            val second = endpoint.received[1]
            val roles = second.messages.map { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull }
            assertTrue(roles.contains("tool"), "the result of the tool did not reach the model: $roles")
            assertTrue("echoed: hi" in second.messages.toString())
            assertEquals(1, events.count { it is AgentEvent.TurnCompleted })
        }

    @Test
    fun `the tool call id survives the round trip`() =
        runTest {
            val tool = RecordingTool()
            val settings = settings()
            endpoint.stream(endpoint.toolChunk(id = "call-42", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("Done.")

            val events =
                overTheWire {
                    textGen(tools = listOf(tool), settings = settings)
                        .streamChat("Echo hi")
                        .toList()
                }

            val ids = events.filterIsInstance<AgentEvent.ToolCallUpdated>().map { it.id }.distinct()
            assertEquals(listOf("call-42"), ids, "the id of the tool call did not survive")
        }

    @Test
    fun `a refused request fails the turn and does not complete it`() =
        runTest {
            val settings = settings()
            endpoint.answer("""{"error":{"message":"Invalid 'Authorization' header or token."}}""", status = 401)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire { textGen(settings = settings).streamChat("Hi").toList() }
                }

            assertEquals(LlmFailure.Kind.UNAUTHORIZED, failure.kind)
        }

    @Test
    fun `an agent failure records one safe diagnostic`() =
        runTest {
            val settings = settings()
            val secret = "sk-test"
            val prompt = "PROMPT_MUST_NOT_LEAK"
            val modelOutput = "MODEL_OUTPUT_MUST_NOT_LEAK"
            val toolPayload = "TOOL_PAYLOAD_MUST_NOT_LEAK"
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            endpoint.answer("""{"error":{"message":"$modelOutput $secret $prompt $toolPayload"}}""", status = 401)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(settings = settings, agentErrorSink = diagnostics::add).streamChat(prompt).toList()
                    }
                }

            assertEquals(LlmFailure.Kind.UNAUTHORIZED, failure.kind)
            assertEquals(401, failure.status)
            assertEquals("The model endpoint refused the request.", failure.message)
            assertEquals(1, diagnostics.size, "agent failure was recorded more than once: $diagnostics")
            val record = diagnostics.single()
            assertEquals("UNAUTHORIZED", record.category)
            assertEquals("openai", record.providerId)
            assertEquals(401, record.httpStatus)
            assertEquals(AdkNames.AGENT, record.agentName)
            assertEquals(0, record.retryCount)
            // ADK 2.2.0 provides invocationId via Plugin.onAgentError; it's an allowlisted correlation id.
            assertTrue(record.correlationId == null || record.correlationId.isNotBlank())
            assertFalse(record.toString().contains(secret))
            assertFalse(record.toString().contains(prompt))
            assertFalse(record.toString().contains(modelOutput))
            assertFalse(record.toString().contains(toolPayload))
            assertFalse(record.toString().contains("Authorization"))
        }

    @Test
    fun `a failed turn still maps the original failure after plugin diagnostics`() =
        runTest {
            val settings = settings()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(settings = settings, agentErrorSink = diagnostics::add).streamChat("Hi").toList()
                    }
                }

            assertEquals(LlmFailure.Kind.INVALID_REQUEST, failure.kind)
            assertEquals(400, failure.status)
            assertEquals(1, diagnostics.size)
            assertEquals("INVALID_REQUEST", diagnostics.single().category)
        }

    @Test
    fun `tool and round bound failures are recorded once with safe metadata`() =
        runTest {
            val settings = settings()
            val tool = FailingTool()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("I could not do that.")

            val events =
                overTheWire {
                    textGen(tools = listOf(tool), settings = settings, agentErrorSink = diagnostics::add)
                        .streamChat("Echo hi")
                        .toList()
                }

            assertEquals(1, events.count { it is AgentEvent.TurnCompleted })
            assertTrue(diagnostics.isEmpty(), "tool failures are handled by the tool error handler: $diagnostics")

            val roundDiagnostics = mutableListOf<AgentErrorDiagnostic>()
            val loopingTool = RecordingTool()
            repeat(4) { round ->
                endpoint.stream(
                    endpoint.toolChunk(id = "call-$round", name = loopingTool.name, arguments = """{"text":"hi"}"""),
                )
            }
            endpoint.stream(endpoint.toolChunk(id = "call-4", name = loopingTool.name, arguments = """{"text":"hi"}"""))

            val roundFailure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(
                            tools = listOf(loopingTool),
                            settings = settings,
                            agentErrorSink = roundDiagnostics::add,
                        ).streamChat("Echo hi").toList()
                    }
                }

            assertEquals(LlmFailure.Kind.PROVIDER, roundFailure.kind)
            assertEquals(1, roundDiagnostics.size)
            assertEquals("PROVIDER", roundDiagnostics.single().category)
            assertNull(roundDiagnostics.single().httpStatus)
            assertFalse(roundDiagnostics.single().toString().contains("call-4"))
            assertFalse(roundDiagnostics.single().toString().contains("The closing model response requested a tool"))
        }

    @Test
    fun `diagnostic sink failure does not replace the original agent failure`() =
        runTest {
            val settings = settings()
            val sinkCalls = AtomicInteger(0)
            val events = mutableListOf<AgentEvent>()
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(
                            settings = settings,
                            agentErrorSink = {
                                sinkCalls.incrementAndGet()
                                throw RuntimeException("sink exploded")
                            },
                        ).streamChat("Hi").collect { events += it }
                    }
                }

            assertEquals(LlmFailure.Kind.INVALID_REQUEST, failure.kind)
            assertEquals(400, failure.status)
            assertEquals(1, sinkCalls.get(), "sink must not be called again for its own failure")
            assertTrue(events.none { it is AgentEvent.TurnCompleted })
        }

    @Test
    fun `diagnostic sink failure does not break a successful turn`() =
        runTest {
            val settings = settings()
            endpoint.streamText("Hello.")

            val sinkCalls = AtomicInteger(0)
            val events =
                overTheWire {
                    textGen(
                        settings = settings,
                        agentErrorSink = {
                            sinkCalls.incrementAndGet()
                            throw RuntimeException("sink exploded")
                        },
                    ).streamChat("Hi").toList()
                }

            val text = events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text }
            assertEquals("Hello.", text)
            assertEquals(1, events.count { it is AgentEvent.TurnCompleted })
            assertEquals(0, sinkCalls.get(), "a finished turn is not a failure and must not be recorded")
        }

    @Test
    fun `diagnostic sink cancellation does not replace the original agent failure`() =
        runTest {
            val settings = settings()
            val sinkCalls = AtomicInteger(0)
            val events = mutableListOf<AgentEvent>()
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)

            // The sink throws a cancellation of its own. The turn was not cancelled:
            // the cancellation belongs to the sink, and the sink does not own the turn.
            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(
                            settings = settings,
                            agentErrorSink = {
                                sinkCalls.incrementAndGet()
                                throw CancellationException("a cancellation the sink saw on its own")
                            },
                        ).streamChat("Hi").collect { events += it }
                    }
                }

            assertEquals(LlmFailure.Kind.INVALID_REQUEST, failure.kind)
            assertEquals(400, failure.status)
            assertEquals(1, sinkCalls.get(), "the sink must not be called again for its own failure")
            assertTrue(events.none { it is AgentEvent.TurnCompleted })
        }

    @Test
    fun `a real cancellation is not swallowed by the diagnostic recorder`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val jobRef = AtomicReference<Job?>(null)
            val diagnostics =
                AgentTurnDiagnostics(
                    providerId = "openai",
                    sink = {
                        sinkCalls.incrementAndGet()
                        // The turn's own coroutine is cancelled while the sink is running.
                        jobRef.get()?.cancel()
                        throw CancellationException("a cancellation the sink saw on its own")
                    },
                )
            val failure = LlmFailure(LlmFailure.Kind.PROVIDER, message = "The model endpoint refused the request.")
            val surfaced = CompletableDeferred<Throwable>()

            val job =
                launch(start = CoroutineStart.LAZY) {
                    try {
                        diagnostics.reportFailure(failure)
                    } catch (cancellation: CancellationException) {
                        surfaced.complete(cancellation)
                        throw cancellation
                    }
                }
            jobRef.set(job)
            job.start()
            job.join()

            assertTrue(job.isCancelled, "the cancellation of the turn must reach the caller")
            assertEquals(1, sinkCalls.get(), "the record is claimed once, even when the sink fails")
            val cause = surfaced.await()
            assertFalse(
                cause.message.orEmpty().contains("a cancellation the sink saw on its own"),
                "the cancellation of the coroutine is the one that surfaces, not the sink's own: $cause",
            )
        }

    @Test
    fun `one HTTP retry is recorded as retryCount one`() =
        runTest {
            val settings = settings()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            // 429 (attempt 1) is retried, 400 (attempt 2) is permanent: 1 real retry.
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429)
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(settings = settings, agentErrorSink = diagnostics::add).streamChat("Hi").toList()
                    }
                }

            assertEquals(LlmFailure.Kind.INVALID_REQUEST, failure.kind)
            assertEquals(2, endpoint.received.size)
            assertEquals(1, diagnostics.size, "agent failure was recorded more than once: $diagnostics")
            assertEquals(1, diagnostics.single().retryCount)
        }

    @Test
    fun `two HTTP retries are recorded as retryCount two`() =
        runTest {
            val settings = settings()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            // 429, 429, 429: initial attempt + 2 retries, then transport gives up.
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429, times = 3)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(settings = settings, agentErrorSink = diagnostics::add).streamChat("Hi").toList()
                    }
                }

            assertEquals(LlmFailure.Kind.RATE_LIMITED, failure.kind)
            assertEquals(3, endpoint.received.size)
            assertEquals(1, diagnostics.size, "agent failure was recorded more than once: $diagnostics")
            assertEquals(2, diagnostics.single().retryCount)
        }

    @Test
    fun `retryCount sums real retries across model calls in one turn`() =
        runTest {
            val settings = settings()
            val tool = RecordingTool()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            // Model call 1: 429 then 200 (1 real retry) -> tool call.
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429)
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            // Model call 2 (after tool result): 429 then 400 (1 real retry) -> permanent failure.
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429)
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        textGen(tools = listOf(tool), settings = settings, agentErrorSink = diagnostics::add)
                            .streamChat("Echo hi")
                            .toList()
                    }
                }

            assertEquals(LlmFailure.Kind.INVALID_REQUEST, failure.kind)
            assertEquals(listOf("hi"), tool.calls)
            assertEquals(4, endpoint.received.size)
            assertEquals(1, diagnostics.size, "agent failure was recorded more than once: $diagnostics")
            assertEquals(2, diagnostics.single().retryCount)
        }

    @Test
    fun `a broken diagnostic sink does not reach the turn's caller`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val diagnostics =
                AgentTurnDiagnostics(
                    providerId = "openai",
                    sink = {
                        sinkCalls.incrementAndGet()
                        throw RuntimeException("sink exploded")
                    },
                )
            val failure = LlmFailure(LlmFailure.Kind.PROVIDER, message = "The model endpoint refused the request.")

            // The recorder owns the registration: a sink that fails is a broken diagnostic,
            // not a broken turn. The failure of the sink is not recorded through the sink.
            diagnostics.reportFailure(failure)
            diagnostics.reportFailure(failure)

            assertEquals(1, sinkCalls.get(), "a failed sink must not be called again")
        }

    @Test
    fun `a cancellation is not registered as an agent failure by the recorder`() =
        runTest {
            val sinkCalls = AtomicInteger(0)
            val diagnostics =
                AgentTurnDiagnostics(
                    providerId = "openai",
                    sink = { sinkCalls.incrementAndGet() },
                )

            diagnostics.reportFailure(CancellationException("the reader stopped the turn"))

            assertEquals(0, sinkCalls.get(), "cancellation must not be recorded as an agent error")
        }

    @Test
    fun `the retry count of one turn does not reach the next turn`() =
        runTest {
            val settings = settings()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            val gen = textGen(settings = settings, agentErrorSink = diagnostics::add)

            // The first turn is retried once: 429, then the permanent refusal.
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429)
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)
            assertFailsWith<LlmFailure> {
                overTheWire { gen.streamChat("Hi").toList() }
            }

            // The second turn is not retried at all: the counter starts again at zero.
            endpoint.answer("""{"error":{"message":"bad request"}}""", status = 400)
            assertFailsWith<LlmFailure> {
                overTheWire { gen.streamChat("Hi again").toList() }
            }

            assertEquals(2, diagnostics.size, "each failed turn records its own failure: $diagnostics")
            assertEquals(listOf(1, 0), diagnostics.map { it.retryCount })
        }

    @Nested
    @Tag("fast")
    inner class Cancellation {
        @Test
        fun `cancelling an open stream closes the HTTP response`() =
            runTest {
                val partial = CompletableDeferred<Unit>()
                val closed = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                endpoint.streamUntilCancelled(endpoint.textChunk("Partial"), release, closed)
                val events = mutableListOf<AgentEvent>()
                val job =
                    launch {
                        overTheWire {
                            textGen(settings = settings()).streamChat("Hi").collect { event ->
                                events += event
                                if (event is AgentEvent.TextDelta) partial.complete(Unit)
                            }
                        }
                    }
                try {
                    overTheWire { withTimeout(10_000) { partial.await() } }
                    job.cancelAndJoin()
                    release.countDown()
                    overTheWire { withTimeout(10_000) { closed.await() } }
                } finally {
                    release.countDown()
                }
                assertTrue(job.isCancelled)
                assertEquals(1, endpoint.received.size)
                assertTrue(events.none { it is AgentEvent.TurnCompleted || it is AgentEvent.Retry })
                assertEquals("Partial", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            }

        @Test
        fun `stopping while the next model response is pending cancels the turn`() =
            runTest {
                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val tool = RecordingTool()
                val settings = settings()
                endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
                endpoint.answer(
                    "{}",
                    beforeResponse = {
                        started.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                    },
                )
                val events = mutableListOf<AgentEvent>()
                val job =
                    launch {
                        overTheWire { textGen(listOf(tool), settings).streamChat("Echo hi").collect { events += it } }
                    }
                try {
                    overTheWire { withTimeout(10_000) { started.await() } }
                    job.cancel()
                } finally {
                    release.countDown()
                }
                job.join()

                assertTrue(job.isCancelled)
                assertEquals(listOf("hi"), tool.calls)
                assertEquals(2, endpoint.received.size)
                assertTrue("echoed: hi" in endpoint.received[1].messages.toString())
                assertTrue(events.none { it is AgentEvent.TurnCompleted })
            }

        @Test
        fun `stopping a suspended tool cancels the turn`() =
            runTest {
                val started = CompletableDeferred<Unit>()
                val operation = CompletableDeferred<String>()
                val cancelled = CompletableDeferred<Unit>()
                val diagnostics = mutableListOf<AgentErrorDiagnostic>()
                val tool =
                    RecordingTool {
                        started.complete(Unit)
                        try {
                            operation.await()
                        } catch (cancellation: CancellationException) {
                            cancelled.complete(Unit)
                            throw cancellation
                        }
                    }
                val settings = settings()
                endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
                endpoint.streamText("Unexpected continuation.")
                val events = mutableListOf<AgentEvent>()
                val job =
                    launch {
                        overTheWire {
                            textGen(listOf(tool), settings, agentErrorSink = diagnostics::add)
                                .streamChat("Echo hi")
                                .collect { events += it }
                        }
                    }

                overTheWire { withTimeout(10_000) { started.await() } }
                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertTrue(cancelled.isCompleted)
                assertCancelledToolTurn(tool, events)
                assertTrue(diagnostics.isEmpty(), "cancellation must not be recorded as an agent error: $diagnostics")
            }

        @Test
        fun `a cancellation originating in the tool cancels the turn`() =
            runTest {
                assertToolOperationCancellation { operation -> operation.await() }
            }

        @Test
        fun `a wrapped tool cancellation reaches the caller without a diagnostic result`() =
            runTest {
                assertToolOperationCancellation { operation ->
                    try {
                        operation.await()
                    } catch (cancellation: CancellationException) {
                        throw IllegalStateException("Tool operation interrupted", cancellation)
                    }
                }
            }

        @Test
        fun `stopping while an error is being worded does not return a diagnostic result`() =
            runTest {
                val handling = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val tool =
                    RecordingTool {
                        throw object : IllegalStateException() {
                            override val message: String
                                get() {
                                    handling.complete(Unit)
                                    check(release.await(10, TimeUnit.SECONDS))
                                    return "The tool failed"
                                }
                        }
                    }
                val settings = settings()
                endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
                endpoint.streamText("Unexpected continuation.")
                val events = mutableListOf<AgentEvent>()
                val job =
                    launch {
                        overTheWire { textGen(listOf(tool), settings).streamChat("Echo hi").collect { events += it } }
                    }
                try {
                    overTheWire { withTimeout(10_000) { handling.await() } }
                    job.cancel()
                } finally {
                    release.countDown()
                }
                job.join()

                assertTrue(job.isCancelled)
                assertCancelledToolTurn(tool, events)
            }

        @Test
        fun `a tool timeout arriving at the error callback remains cancellation`() =
            runTest {
                val tool = RecordingTool { withTimeout(0) { error("Never executed") } }
                val settings = settings()
                endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
                endpoint.streamText("Unexpected continuation.")
                val events = mutableListOf<AgentEvent>()

                assertFailsWith<CancellationException> {
                    overTheWire { textGen(listOf(tool), settings).streamChat("Echo hi").collect { events += it } }
                }
                assertCancelledToolTurn(tool, events)
            }

        private suspend fun assertToolOperationCancellation(await: suspend (CompletableDeferred<String>) -> String) {
            val started = CompletableDeferred<Unit>()
            val operation = CompletableDeferred<String>()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            val tool =
                RecordingTool {
                    started.complete(Unit)
                    await(operation)
                }
            val settings = settings()
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("Unexpected continuation.")
            val events = mutableListOf<AgentEvent>()
            val cause = CompletableDeferred<Throwable?>()
            overTheWire {
                coroutineScope {
                    val job =
                        launch {
                            textGen(listOf(tool), settings, agentErrorSink = diagnostics::add)
                                .streamChat("Echo hi")
                                .collect { events += it }
                        }
                    job.invokeOnCompletion { cause.complete(it) }
                    withTimeout(10_000) { started.await() }
                    operation.cancel(CancellationException("Tool operation cancelled"))
                    withTimeout(10_000) { job.join() }
                    assertTrue(job.isCancelled, "The cancelled operation completed the turn normally: $events")
                    assertTrue(
                        cause.await() is CancellationException,
                        "Cancellation must reach the caller: ${cause.await()}",
                    )
                }
            }
            assertCancelledToolTurn(tool, events)
            assertTrue(diagnostics.isEmpty(), "cancellation must not be recorded as an agent error: $diagnostics")
        }

        private fun assertCancelledToolTurn(
            tool: RecordingTool,
            events: List<AgentEvent>,
        ) {
            assertEquals(listOf("hi"), tool.calls)
            assertEquals(1, endpoint.received.size, "The model must not receive a tool error or start another request")
            assertTrue(events.none { it is AgentEvent.TurnCompleted })
            assertTrue(
                events.filterIsInstance<AgentEvent.ToolCallUpdated>().none {
                    it.status == ToolCallStatus.FAILED ||
                        it.status == ToolCallStatus.COMPLETED
                },
            )
        }
    }

    @Test
    fun `the round bound is the app's and not ADK's`() =
        runTest {
            val tool = RecordingTool()
            val settings = settings()
            // A model that never stops asking for tools: the bound is what stops it.
            repeat(4) { round ->
                endpoint.stream(
                    endpoint.toolChunk(id = "call-$round", name = tool.name, arguments = """{"text":"hi"}"""),
                )
            }
            endpoint.streamText("I am done.")

            overTheWire { textGen(tools = listOf(tool), settings = settings).streamChat("Echo hi").toList() }

            val calls = endpoint.received.size
            assertEquals(
                5,
                calls,
                "the model was asked $calls times: the app's bound is four rounds and a closing answer",
            )
            assertTrue(
                endpoint.received
                    .last()
                    .toolNames()
                    .isEmpty(),
                "the closing call was still offered the tools",
            )
        }

    @Test
    fun `the key of the profile is the key of the request`() =
        runTest {
            val settings = settings()
            endpoint.streamText("Hello.")

            overTheWire { textGen(settings = settings).streamChat("Hi").toList() }
            assertEquals("Bearer sk-test", endpoint.received.last().authorization)

            // The profile switched: the next request carries the new key, not the old one.
            secure.write(OpenAiConfig.KEY_OPENAI, "sk-other")
            endpoint.streamText("Hello again.")
            overTheWire { textGen(settings = settings).streamChat("Hi").toList() }

            assertEquals(
                "Bearer sk-other",
                endpoint.received.last().authorization,
                "the request carried another profile's key",
            )
        }

    @Test
    fun `a question without tools is answered by the completion port`() =
        runTest {
            val settings = settings()
            endpoint.answer(
                """{"id":"1","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"A short paragraph."},"finish_reason":"stop"}]}""",
            )

            val answer =
                overTheWire {
                    AdkCompletionPort(AdkProvider(secure, settings)).complete(
                        messages =
                            listOf(
                                ChatMessage.System("You are a persona."),
                                ChatMessage.User("A question."),
                            ),
                        model = ModelId(provider = "openai", model = "test-model"),
                    )
                }.text

            assertEquals("A short paragraph.", answer)
            val request = endpoint.received.single()
            assertEquals("/v1/chat/completions", request.path)
            assertFalse(request.stream, "a question is not a stream")
            val roles = request.messages.map { it.jsonObject["role"]?.jsonPrimitive?.contentOrNull }
            assertEquals(listOf("system", "user"), roles, "the question did not reach the model as it was asked")
        }

    @Test
    fun `a tool that is switched off is not offered to the model`() =
        runTest {
            val tool = RecordingTool()
            val settings = settings()
            switchToolOff(tool.name)
            endpoint.streamText("I have nothing to call.")

            overTheWire { textGen(tools = listOf(tool), settings = settings).streamChat("Echo hi").toList() }

            assertTrue(
                endpoint.received
                    .first()
                    .toolNames()
                    .isEmpty(),
                "a switched-off tool was offered to the model: ${endpoint.received.first().toolNames()}",
            )
        }

    @Test
    fun `a failed tool call is worded for the model`() =
        runTest {
            val tool = FailingTool()
            val settings = settings()
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("I could not do that.")

            val events =
                overTheWire {
                    textGen(tools = listOf(tool), settings = settings)
                        .streamChat("Echo hi")
                        .toList()
                }

            val updates = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals(ToolCallStatus.FAILED, updates.last().status, "the failed call was not marked as failed")

            val second = endpoint.received[1]
            val said = second.messages.joinToString(" ") { it.jsonObject["content"].toString() }
            assertTrue("The tool failed" in said, "the model was not told what went wrong: $said")
            assertEquals(1, events.count { it is AgentEvent.TurnCompleted })
        }

    @Test
    fun `the second turn of a conversation carries the first one`() =
        runTest {
            val settings = settings()
            val sessions = AdkSessionService()
            val session = AgentSession(id = "chat-1")

            endpoint.streamText("First answer.")
            overTheWire {
                textGen(
                    settings = settings,
                    sessions = sessions,
                ).streamChat("First question", session = session).toList()
            }

            endpoint.streamText("Second answer.")
            overTheWire {
                textGen(
                    settings = settings,
                    sessions = sessions,
                ).streamChat("Second question", session = session).toList()
            }

            val second = endpoint.received[1]
            val contents = second.messages.map { it.jsonObject["content"]?.jsonPrimitive?.contentOrNull }
            assertTrue(
                contents.any { it?.contains("First question") == true },
                "the earlier turn was lost: $contents",
            )
        }

    @Test
    fun `a conversation the runtime does not know is restored from the app's transcript`() =
        runTest {
            val settings = settings()
            val sessions = AdkSessionService()
            val session =
                AgentSession(
                    id = "chat-1",
                    history =
                        listOf(
                            ChatMessage.User("What came before"),
                            ChatMessage.Assistant("The earlier answer."),
                        ),
                )

            endpoint.streamText("Hello.")
            overTheWire {
                textGen(
                    settings = settings,
                    sessions = sessions,
                ).streamChat("And now?", session = session).toList()
            }

            val first = endpoint.received.first()
            val contents = first.messages.map { it.jsonObject["content"]?.jsonPrimitive?.contentOrNull }
            assertTrue(
                contents.any { it?.contains("What came before") == true },
                "the transcript was not handed to the runtime: $contents",
            )
        }

    @Test
    fun `each rate limit retry is reported once and keeps the request key`() =
        runTest {
            val settings = settings()
            val profiles = FakeProfileRepository()
            val storage = ProfileAwareSecureStorage(secure, profiles)
            storage.write(OpenAiConfig.KEY_OPENAI, "sk-test")
            val otherProfile = ProfileId.fromString("other")
            profiles.setActiveProfile(otherProfile)
            storage.write(OpenAiConfig.KEY_OPENAI, "sk-other")
            profiles.setActiveProfile(ProfileId.default)
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            endpoint.answer(
                """{"error":{"message":"slow down"}}""",
                status = 429,
                beforeResponse = {
                    started.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                },
            )
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429)
            endpoint.streamText("Hello.")

            val events = mutableListOf<AgentEvent>()
            val job =
                launch {
                    overTheWire {
                        textGen(settings = settings, storage = storage).streamChat("Hi").collect {
                            events +=
                                it
                        }
                    }
                }
            try {
                overTheWire { withTimeout(10_000) { started.await() } }
                profiles.setActiveProfile(otherProfile)
                settings.setAiModel("MiniMax-M2.1")
                settings.setAiBaseUrl("http://127.0.0.1:1/other")
            } finally {
                release.countDown()
            }
            job.join()

            assertEquals(3, endpoint.received.size)
            assertTrue(endpoint.received.all { it.authorization == "Bearer sk-test" })
            assertTrue(endpoint.received.all { it.model == "test-model" && it.path == "/v1/chat/completions" })
            assertEquals(
                listOf(AgentEvent.Retry(1, 2), AgentEvent.Retry(2, 2)),
                events.filterIsInstance<AgentEvent.Retry>(),
            )
            assertTrue(AgentEvent.TurnCompleted in events)
        }

    @Test
    fun `transient failures exhaust one HTTP retry budget`() =
        runTest {
            val settings = settings()
            for (status in listOf(429, 503)) {
                val before = endpoint.received.size
                endpoint.answer("""{"error":{"message":"unavailable"}}""", status = status, times = 3)
                val events = mutableListOf<AgentEvent>()

                assertFailsWith<LlmFailure> {
                    overTheWire { textGen(settings = settings).streamChat("Hi").collect { events += it } }
                }

                assertEquals(3, endpoint.received.size - before, "HTTP $status")
                assertEquals(
                    listOf(AgentEvent.Retry(1, 2), AgentEvent.Retry(2, 2)),
                    events.filterIsInstance<AgentEvent.Retry>(),
                )
                assertFalse(AgentEvent.TurnCompleted in events)
            }
        }

    @Test
    fun `permanent failures are not retried`() =
        runTest {
            val settings = settings()
            for (status in listOf(400, 401, 403, 404)) {
                val before = endpoint.received.size
                endpoint.answer("""{"error":{"message":"refused"}}""", status = status)
                val events = mutableListOf<AgentEvent>()

                assertFailsWith<LlmFailure> {
                    overTheWire { textGen(settings = settings).streamChat("Hi").collect { events += it } }
                }

                assertEquals(1, endpoint.received.size - before, "HTTP $status")
                assertTrue(events.none { it is AgentEvent.Retry || it is AgentEvent.TurnCompleted })
            }
        }

    @Test
    fun `a broken stream is not restarted after partial output`() =
        runTest {
            val settings = settings()
            val partialReceived = CountDownLatch(1)
            endpoint.truncatedStream(endpoint.textChunk("Partial"), partialReceived)
            endpoint.streamText("Partial again.")
            val events = mutableListOf<AgentEvent>()

            assertFailsWith<LlmFailure> {
                overTheWire {
                    textGen(settings = settings).streamChat("Hi").collect {
                        events += it
                        if (it is AgentEvent.TextDelta) partialReceived.countDown()
                    }
                }
            }

            assertEquals(1, endpoint.received.size)
            assertEquals("Partial", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(events.none { it is AgentEvent.Retry || it is AgentEvent.TurnCompleted })
        }

    @Test
    fun `retrying the next model call does not execute the previous tool again`() =
        runTest {
            val settings = settings()
            val tool = RecordingTool()
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.answer("""{"error":{"message":"unavailable"}}""", status = 503)
            endpoint.streamText("Done.")

            val events = overTheWire { textGen(listOf(tool), settings).streamChat("Echo hi").toList() }

            assertEquals(3, endpoint.received.size)
            assertEquals(listOf("hi"), tool.calls)
            assertEquals(endpoint.received[1].messages, endpoint.received[2].messages)
            assertEquals(listOf(AgentEvent.Retry(1, 2)), events.filterIsInstance<AgentEvent.Retry>())
            assertTrue(AgentEvent.TurnCompleted in events)
        }

    @Test
    fun `cancelling a request waiting to retry prevents another attempt`() =
        runTest {
            val settings = settings()
            val sent = CompletableDeferred<Unit>()
            endpoint.answer("""{"error":{"message":"slow down"}}""", status = 429, retryAfter = "60", sent = sent)
            val events = mutableListOf<AgentEvent>()
            val diagnostics = mutableListOf<AgentErrorDiagnostic>()
            val job =
                launch {
                    overTheWire {
                        textGen(settings = settings, agentErrorSink = diagnostics::add)
                            .streamChat("Hi")
                            .collect { events += it }
                    }
                }

            overTheWire { withTimeout(10_000) { sent.await() } }
            // The response is already sent, and ADK is waiting for the 60-second Retry-After.
            // A short real-time join proves that the turn remains suspended before cancellation.
            assertNull(overTheWire { withTimeoutOrNull(1_000) { job.join() } })
            job.cancelAndJoin()

            assertTrue(job.isCancelled, "the cancellation reaches the caller; it is not an LlmFailure")
            assertEquals(1, endpoint.received.size)
            assertTrue(events.none { it is AgentEvent.Retry || it is AgentEvent.TurnCompleted })
            assertTrue(diagnostics.isEmpty(), "cancellation must not be recorded as an agent error: $diagnostics")
        }

    @Test
    fun `live tool history survives stale seed but restart restores text only`() =
        runTest {
            val settings = settings()
            val tool = RecordingTool()
            val sessions = AdkSessionService()
            val session = AgentSession(id = "chat-1")
            endpoint.stream(endpoint.toolChunk(id = "call-1", name = tool.name, arguments = """{"text":"hi"}"""))
            endpoint.streamText("First answer.")
            overTheWire {
                textGen(
                    listOf(tool),
                    settings,
                    sessions,
                ).streamChat("First question", session = session).toList()
            }

            val stale = session.copy(history = listOf(ChatMessage.User("Stale text")))
            endpoint.streamText("Second answer.")
            overTheWire {
                textGen(
                    listOf(tool),
                    settings,
                    sessions,
                ).streamChat("Second question", session = stale).toList()
            }
            val live = endpoint.received[2].messages.toString()
            assertTrue("First question" in live && "First answer." in live && "call-1" in live)
            assertFalse("Stale text" in live)

            val restored =
                session.copy(
                    history = listOf(ChatMessage.User("First question"), ChatMessage.Assistant("First answer.")),
                )
            endpoint.streamText("After restart.")
            val events =
                overTheWire {
                    textGen(
                        listOf(tool),
                        settings,
                        AdkSessionService(),
                    ).streamChat("Third question", session = restored).toList()
                }
            val restarted = endpoint.received[3].messages.toString()
            assertTrue("First question" in restarted && "First answer." in restarted)
            assertFalse("call-1" in restarted)
            assertFalse("Second question" in restarted)
            assertTrue(events.none { it is AgentEvent.ToolCallUpdated })
            assertEquals(listOf("hi"), tool.calls)
            assertEquals(4, endpoint.received.size)
        }

    @Test
    fun `catalogue only offers models compatible with chat completions when routes are advertised`() =
        runTest {
            endpoint.answer(
                """{"data":[{"id":"messages-only","supported_endpoints":["/messages"]},
                    {"id":"chat-only","supported_endpoints":["/chat/completions"]},
                    {"id":"both","supported_endpoints":["/messages","/chat/completions"]},
                    {"id":"legacy"}]}""",
            )
            val models =
                overTheWire {
                    HttpClient().use { AdkModelCatalog(it).list(endpoint.baseUrl, "sk-test") }
                }

            assertEquals(listOf("chat-only", "both", "legacy"), models)
            assertEquals("/v1/models", endpoint.received.single().path)
        }

    @Test
    fun `a refused question fails with the kind the app acts on`() =
        runTest {
            val settings = settings()
            // The transport retries a rate-limited request, so the refusal is scripted for
            // every attempt the transport makes.
            endpoint.answer("""{"error":{"message":"nope"}}""", status = 429, times = 3)

            val failure =
                assertFailsWith<LlmFailure> {
                    overTheWire {
                        AdkCompletionPort(AdkProvider(secure, settings)).complete(
                            messages = listOf(ChatMessage.User("A question.")),
                            model = ModelId(provider = "openai", model = "test-model"),
                        )
                    }
                }

            assertEquals(LlmFailure.Kind.RATE_LIMITED, failure.kind)
        }

    @Nested
    @Tag("fast")
    inner class Audit {
        @Test
        fun `provider catalogue selections reach the real transport and completion port`() =
            runTest {
                for ((provider, id) in listOf(
                    LlmProvider.MINIMAX to "MiniMax-M2.1",
                    LlmProvider.COMMANDCODE to "provider/model",
                )) {
                    val settings = settings()
                    settings.setAiProvider(provider.id)
                    settings.setAiModel(id)
                    val resolver = SettingsModelResolver(settings, remoteConfig)
                    val adapter = AdkProvider(secure, settings)
                    endpoint.streamText("Done")
                    val agent =
                        AdkTextGen(
                            modelCatalog = catalog,
                            provider = adapter,
                            settings = settings,
                            remoteConfigPort = remoteConfig,
                            sessions = AdkSessionService(),
                            allTools = emptyList(),
                        )
                    overTheWire { agent.streamChat("Hi").toList() }
                    assertEquals(id, endpoint.received.last().model)
                    assertEquals("Bearer sk-test", endpoint.received.last().authorization)
                    assertEquals(ModelId(provider.id, id), resolver.resolve())
                    endpoint.answer(
                        """{"id":"1","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"Done"},"finish_reason":"stop"}]}""",
                    )
                    assertEquals(
                        "Done",
                        overTheWire { AdkCompletionPort(adapter).answer("Persona", "Question", resolver) },
                    )
                    assertEquals(id, endpoint.received.last().model)
                }
            }

        @Test
        fun `a profile switch during request preparation prevents an old conversation request`() =
            runTest {
                val profiles = FakeProfileRepository()
                val storage =
                    object : SecureStoragePort by secure {
                        override suspend fun read(key: String): String? {
                            profiles.setActiveProfile(ProfileId.fromString("other"))
                            return secure.read(key)
                        }
                    }
                val settings = settings()
                val agent =
                    AdkTextGen(
                        modelCatalog = catalog,
                        provider = AdkProvider(storage, settings),
                        settings = settings,
                        remoteConfigPort = remoteConfig,
                        sessions = AdkSessionService(),
                        allTools = emptyList(),
                        conversationOwner = { profiles.activeProfileId.value.value },
                    )
                assertFailsWith<CancellationException> {
                    overTheWire { agent.streamChat("Hi", session = AgentSession("chat-1")).toList() }
                }
                assertTrue(endpoint.received.isEmpty())
            }

        @Test
        fun `one shot requests leave no sessions in the conversation store`() =
            runTest {
                val sessions = AdkSessionService()
                val agent = textGen(settings = settings(), sessions = sessions)
                repeat(3) { endpoint.streamText("Done") }
                repeat(3) { assertEquals("Done", overTheWire { agent.generate("Hi").getOrThrow() }) }
                assertTrue(sessions.listSessions(AdkNames.APP, AdkNames.USER).sessions.isEmpty())
            }

        @Test
        fun `catalogue skips malformed entries and handles wrong root shapes`() =
            runTest {
                endpoint.answer("""{"data":{}}""")
                endpoint.answer(
                    """{"models":[{"id":{}},{"name":"valid"},{"id":null},{"id":""},{"id":"bad-route","supported_endpoints":"/messages"},42]}""",
                )
                endpoint.answer("not json")
                overTheWire {
                    HttpClient().use { http ->
                        val catalog = AdkModelCatalog(http)
                        assertEquals(emptyList(), catalog.list(endpoint.baseUrl, "sk-test"))
                        assertEquals(listOf("valid"), catalog.list(endpoint.baseUrl, "sk-test"))
                        assertEquals(emptyList(), catalog.list(endpoint.baseUrl, "sk-test"))
                    }
                }
            }

        @Test
        fun `catalogue reports HTTP failure codes without exposing provider text`() =
            runTest {
                overTheWire {
                    HttpClient().use { http ->
                        val catalog = AdkModelCatalog(http)
                        for ((status, kind) in mapOf(
                            401 to LlmFailure.Kind.UNAUTHORIZED,
                            403 to LlmFailure.Kind.UNAUTHORIZED,
                            429 to LlmFailure.Kind.RATE_LIMITED,
                            503 to LlmFailure.Kind.PROVIDER,
                        )) {
                            endpoint.answer("""{"error":{"code":"sk-test"}}""", status = status)
                            val failure = assertFailsWith<LlmFailure> { catalog.list(endpoint.baseUrl, "sk-test") }
                            assertEquals(kind, failure.kind)
                            assertEquals(status, failure.status)
                            assertFalse("sk-test" in failure.stackTraceToString())
                        }
                    }
                }
                assertEquals(4, endpoint.received.size)
            }

        @Test
        fun `provider error code cannot escape in a logged exception`() =
            runTest {
                val settings = settings()
                endpoint.answer("""{"error":{"code":"sk-test","message":"private content"}}""", status = 401)
                val failure =
                    assertFailsWith<LlmFailure> {
                        overTheWire { textGen(settings = settings).streamChat("Hi").toList() }
                    }
                assertEquals(LlmFailure.Kind.UNAUTHORIZED, failure.kind)
                assertFalse("sk-test" in failure.stackTraceToString())
                assertFalse("private content" in failure.stackTraceToString())
            }

        @Test
        fun `completion preserves the ordered assistant messages in its input`() =
            runTest {
                val settings = settings()
                endpoint.answer(
                    """{"id":"1","object":"chat.completion","created":1,"model":"test-model","choices":[{"index":0,"message":{"role":"assistant","content":"Done"},"finish_reason":"stop"}]}""",
                )
                val response =
                    overTheWire {
                        AdkCompletionPort(AdkProvider(secure, settings)).complete(
                            listOf(
                                ChatMessage.System("Persona"),
                                ChatMessage.User("Question"),
                                ChatMessage.Assistant("Previous answer"),
                                ChatMessage.User("Follow up"),
                            ),
                            ModelId(provider = "openai", model = "test-model"),
                        )
                    }
                assertEquals("Done", response.text)
                val messages = endpoint.received.single().messages
                assertEquals(
                    listOf("system", "user", "assistant", "user"),
                    messages.map {
                        it.jsonObject["role"]?.jsonPrimitive?.content
                    },
                )
                assertTrue("Previous answer" in messages.toString())
            }

        @Test
        fun `a tool call in the closing response cannot execute a fifth round`() =
            runTest {
                val tool = RecordingTool()
                repeat(5) { round ->
                    endpoint.stream(endpoint.toolChunk("call-$round", tool.name, """{"text":"hi"}"""))
                }
                val events = mutableListOf<AgentEvent>()
                val failure =
                    runCatching {
                        overTheWire { textGen(listOf(tool), settings()).streamChat("Hi").collect { events += it } }
                    }.exceptionOrNull()
                assertEquals(4, tool.calls.size)
                assertEquals(5, endpoint.received.size)
                assertTrue(
                    endpoint.received
                        .last()
                        .toolNames()
                        .isEmpty(),
                )
                assertTrue(failure is LlmFailure)
                assertTrue(events.none { it is AgentEvent.TurnCompleted })
            }

        @Test
        fun `one model response can complete and fail independent tool calls`() =
            runTest {
                val tool = RecordingTool(name = "success")
                val failing = FailingTool()
                endpoint.stream(
                    """{"id":"1","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[""" +
                        """{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call-ok","type":"function",""" +
                        """"function":{"name":"success","arguments":"{\"text\":\"hi\"}"}},""" +
                        """{"index":1,"id":"call-failed","type":"function",""" +
                        """"function":{"name":"echo_task","arguments":"{\"text\":\"hi\"}"}}]},""" +
                        """"finish_reason":"tool_calls"}]}""",
                )
                endpoint.streamText("Done.")
                val events = overTheWire { textGen(listOf(tool, failing), settings()).streamChat("Hi").toList() }
                val statuses =
                    events.filterIsInstance<AgentEvent.ToolCallUpdated>().groupBy { it.id }.mapValues { (_, updates) ->
                        updates.map { it.status }
                    }
                assertEquals(listOf(ToolCallStatus.RUNNING, ToolCallStatus.COMPLETED), statuses["call-ok"])
                assertEquals(listOf(ToolCallStatus.RUNNING, ToolCallStatus.FAILED), statuses["call-failed"])
                val results =
                    endpoint.received[1]
                        .messages
                        .filter {
                            it.jsonObject["role"]?.jsonPrimitive?.content ==
                                "tool"
                        }.associateBy { it.jsonObject["tool_call_id"]?.jsonPrimitive?.content }
                assertTrue("echoed: hi" in results.getValue("call-ok").toString())
                assertTrue("The tool failed" in results.getValue("call-failed").toString())
                assertEquals(1, events.count { it is AgentEvent.TurnCompleted })
            }

        @Test
        fun `integral JSON arguments still decode into typed integer fields`() =
            runTest {
                val received = CompletableDeferred<JsonElement>()
                val tool =
                    object : AppTool {
                        override val name = "typed_tool"
                        override val description = "Records typed arguments."
                        override val definition =
                            ToolDefinition(
                                name,
                                description,
                                """{"type":"object","required":["count"],"minProperties":1,"properties":{"count":{"type":"integer","minimum":1,"maximum":10,"default":7},"nested":{"type":"object","properties":{"values":{"type":"array","minItems":1,"items":{"anyOf":[{"type":"null"},{"type":"number"},{"type":"boolean"},{"type":"string","minLength":1,"maxLength":8}]}}}},"title":{"type":"object"}}}""",
                            )

                        override suspend fun execute(arguments: JsonElement): String {
                            received.complete(arguments)
                            return "Done"
                        }
                    }
                val settings = settings()
                endpoint.stream(
                    endpoint.toolChunk(
                        "call-typed",
                        tool.name,
                        """{"count":7,"nested":{"values":[2,true,null,"text",1.25]},"title":{"secret":"private"},"large":9007199254740993}""",
                    ),
                )
                endpoint.streamText("Done")
                val events = overTheWire { textGen(listOf(tool), settings).streamChat("Hi").toList() }
                val parameters =
                    endpoint.received
                        .first()
                        .tools!!
                        .single()
                        .jsonObject["function"]!!
                        .jsonObject["parameters"]!!
                        .jsonObject
                val properties = parameters["properties"]!!.jsonObject
                val count = properties["count"]!!.jsonObject
                assertEquals("integer", count["type"]!!.jsonPrimitive.content)
                assertEquals(1.0, count["minimum"]!!.jsonPrimitive.content.toDouble())
                assertEquals(10.0, count["maximum"]!!.jsonPrimitive.content.toDouble())
                assertEquals("7", count["default"]!!.jsonPrimitive.content)
                assertEquals("1", parameters["minProperties"]!!.jsonPrimitive.content)
                assertEquals(listOf("count"), parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content })
                val values = properties["nested"]!!.jsonObject["properties"]!!.jsonObject["values"]!!.jsonObject
                assertEquals("array", values["type"]!!.jsonPrimitive.content)
                assertEquals("1", values["minItems"]!!.jsonPrimitive.content)
                assertEquals(
                    listOf(
                        "null",
                        "number",
                        "boolean",
                        "string",
                    ),
                    values["items"]!!.jsonObject["anyOf"]!!.jsonArray.map {
                        it.jsonObject["type"]!!.jsonPrimitive.content
                    },
                )
                assertTrue(
                    events.filterIsInstance<AgentEvent.ToolCallUpdated>().all {
                        "private" !in
                            it.summary.orEmpty()
                    },
                )
                assertTrue(received.isCompleted)
                val expected =
                    Json.parseToJsonElement(
                        """{"count":7,"nested":{"values":[2,true,null,"text",1.25]},"title":{"secret":"private"}}""",
                    )
                val actual = received.await().jsonObject
                assertEquals(expected, JsonObject(actual - "large"))
                // ADK has already rounded this number to a Double. Do not make it look like an
                // exact Long to a typed tool; it must be rejected by the integer decoder.
                assertNull(actual.getValue("large").jsonPrimitive.longOrNull)
            }
    }
}
