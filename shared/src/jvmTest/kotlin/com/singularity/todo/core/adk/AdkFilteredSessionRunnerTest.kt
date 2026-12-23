package com.singularity.todo.core.adk

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.GetSessionConfig
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * What a narrow session really shows the model.
 *
 * The service's own tests prove that a view is a view: it does not change the memory, and the
 * memory keeps everything. That is not the same as knowing what the *model* is shown, and the
 * difference is where the danger lives: a window that cuts a tool call away from its answer, or
 * that drops an old correction the user meant to keep, is a window that changes the answer.
 *
 * So the runtime is driven here the way ADK drives it - a real [InMemoryRunner] and a scripted
 * model that records every request - and every claim is made about the request the model received.
 *
 * Two things are proved here, and they are not the same thing: the events of the *current*
 * invocation stay together, and an *earlier* tool pair does not necessarily survive the window.
 * A count of events knows nothing about where a pair begins and where it ends.
 *
 * The runtime under test configures **no compaction and no rewind**: [InMemoryRunner] takes an
 * agent and nothing else, so nothing summarises the events that fall out of the window, and
 * nothing rewinds the conversation to an earlier point. A window here is the whole of the
 * policy - which is exactly what the production rollout decision is about.
 */
@Tag("fast")
class AdkFilteredSessionRunnerTest {
    @Test
    fun `the model sees the whole history when nothing is configured`() =
        runTest {
            val harness = Harness()
            harness.event("one", 1_000)
            harness.event("two", 2_000)

            harness.run("hello", null)

            assertEquals(
                listOf("one", "two", "hello"),
                harness.model.requests
                    .single()
                    .texts(),
                "without a config the model sees the conversation as it is",
            )
        }

    @Test
    fun `a recent count narrows what the model sees and leaves the memory whole`() =
        runTest {
            val harness = Harness()
            listOf("one", "two", "three", "four").forEachIndexed { index, text ->
                harness.event(text, 1_000L * (index + 1))
            }

            harness.run("hello", GetSessionConfig(numRecentEvents = 2))

            assertEquals(
                listOf("three", "four", "hello"),
                harness.model.requests
                    .single()
                    .texts(),
                "the model sees the window and the turn it is in",
            )
            assertEquals(
                listOf("one", "two", "three", "four", "hello", "done"),
                harness.memoryTexts(),
                "the memory keeps everything, including what the model did not see",
            )
        }

    @Test
    fun `a timestamp narrows what the model sees`() =
        runTest {
            val harness = Harness()
            listOf("one", "two", "three").forEachIndexed { index, text ->
                harness.event(text, 1_000L * (index + 1))
            }

            harness.run("hello", GetSessionConfig(afterTimestamp = Instant.fromEpochMilliseconds(2_000)))

            assertEquals(
                listOf("two", "three", "hello"),
                harness.model.requests
                    .single()
                    .texts(),
            )
        }

    @Test
    fun `a window of zero leaves the model with the turn it is in`() =
        runTest {
            val harness = Harness()
            harness.event("one", 1_000)

            harness.run("hello", GetSessionConfig(numRecentEvents = 0))

            assertEquals(
                listOf("hello"),
                harness.model.requests
                    .single()
                    .texts(),
            )
            assertEquals(listOf("one", "hello", "done"), harness.memoryTexts())
        }

    @Test
    fun `both filters together narrow the history the model sees`() =
        runTest {
            val harness = Harness()
            listOf("one", "two", "three", "four").forEachIndexed { index, text ->
                harness.event(text, 1_000L * (index + 1))
            }

            harness.run(
                "hello",
                GetSessionConfig(
                    numRecentEvents = 2,
                    afterTimestamp = Instant.fromEpochMilliseconds(4_000),
                ),
            )

            assertEquals(
                listOf("four", "hello"),
                harness.model.requests
                    .single()
                    .texts(),
                "the last two events are taken first, and the timestamp then cuts into them",
            )
        }

    @Test
    fun `a tool call and its answer of the current run stay together even in the narrowest window`() =
        runTest {
            val harness = Harness()
            harness.event("one", 1_000)
            harness.model.script(callTo("echo", "hi"))
            harness.model.script(modelText("all done"))

            harness.run("hello", GetSessionConfig(numRecentEvents = 1))

            val second = harness.model.requests[1]
            assertEquals(
                listOf("echo"),
                second.parts().mapNotNull { it.functionCall?.name },
                "the call is in the request the model answers",
            )
            assertEquals(
                listOf("echo"),
                second.parts().mapNotNull { it.functionResponse?.name },
                "and so is its answer: a window that split the pair would break the tool",
            )
            assertEquals(listOf("hi"), harness.tool.calls)
        }

    @Test
    fun `every tool round of the current run keeps its call and its answer together`() =
        runTest {
            val harness = Harness()
            harness.model.script(callTo("echo", "one", "call-1"))
            harness.model.script(callTo("echo", "two", "call-2"))
            harness.model.script(modelText("all done"))

            harness.run("hello", GetSessionConfig(numRecentEvents = 1))

            val requests = harness.model.requests
            assertEquals(3, requests.size, "two tool rounds and an answer are three requests")
            val second = requests[1]
            assertEquals(
                listOf("echo"),
                second.parts().mapNotNull { it.functionCall?.name },
                "the call of the first round is in the request it answers",
            )
            assertEquals(
                listOf("echo"),
                second.parts().mapNotNull { it.functionResponse?.name },
                "and so is its answer",
            )
            val third = requests[2]
            assertEquals(
                listOf("echo", "echo"),
                third.parts().mapNotNull { it.functionCall?.name },
                "the second round sees both calls",
            )
            assertEquals(
                listOf("echo", "echo"),
                third.parts().mapNotNull { it.functionResponse?.name },
                "and both answers: a window of one event never splits a pair",
            )
            assertEquals(listOf("one", "two"), harness.tool.calls)
        }

    /**
     * The boundary of the window does not care about tool pairs.
     *
     * The two tests above are about the *current* run: the events of the invocation are appended
     * to the view as they happen, so a window of one event still holds the call and its answer.
     * A pair that was completed *before* the run is a different matter - the window counts
     * events, and the count can end between the two halves of a pair that is already history.
     *
     * This is what makes that visible: the pair is saved before the run, the window ends between
     * its halves, and the request shows what is left of it. Nothing here is a defect of the
     * adapter - the adapter applies the filters ADK applies - it is the limit of counting events.
     */
    @Test
    fun `a window can cut an earlier tool pair in half`() =
        runTest {
            val harness = Harness()
            // A pair that was completed before this run: the call and its answer.
            harness.event("hello", 1_000)
            harness.toolCallEvent("call-1", "one")
            harness.toolResponseEvent("call-1", "one")
            // Three events after the pair, so that a window of four ends between its two halves.
            harness.event("all done", 4_000)
            harness.event("later one", 5_000)
            harness.event("later two", 6_000)
            harness.model.script(modelText("answer"))

            harness.run("again", GetSessionConfig(numRecentEvents = 4))

            val request = harness.model.requests.single()
            assertTrue(
                request.parts().none { it.functionCall?.name == "echo" },
                "the call is out of the window: the last four events of six start at the answer",
            )
            assertTrue(
                request.parts().none { it.functionResponse?.name == "echo" },
                "and what is left of the pair is no longer a pair: an answer without its call is not an answer",
            )
            assertTrue(
                request.texts().any { it.contains("echo") },
                "the answer of the earlier call still reaches the model, as text rather than as a response",
            )

            val memory = harness.memory()
            assertEquals(
                1,
                memory.events.count { it.functionCalls().isNotEmpty() },
                "the memory keeps the call of the pair",
            )
            assertEquals(
                1,
                memory.events.count { it.functionResponses().isNotEmpty() },
                "and its answer: the window lost the pair from the model, not from the conversation",
            )
        }

    @Test
    fun `a state written by a tool reaches the run and the canonical session`() =
        runTest {
            val harness = Harness()
            // The conversation has to exist before the run: a session that is missing is created
            // fresh, and a fresh session has no history to narrow.
            harness.event("one", 1_000)
            harness.tool.writes = mapOf("kept" to "written", "temp:note" to "for the run")
            harness.model.script(callTo("echo", "one", "call-1"))
            harness.model.script(callTo("echo", "two", "call-2"))
            harness.model.script(modelText("all done"))

            harness.run("hello", GetSessionConfig(numRecentEvents = 1))

            assertEquals(
                "written",
                harness.tool.seenState.getOrNull(1),
                "the second round reads the state the first round wrote: the run sees its own delta",
            )
            assertEquals(
                "written",
                harness.memory().state["kept"],
                "and the canonical session has it too",
            )
            assertNull(
                harness.memory().state["temp:note"],
                "a temporary key is not history: it never reaches the canonical session",
            )
        }

    @Test
    fun `an old correction falls out of a narrow window`() =
        runTest {
            val harness = Harness()
            harness.event("my name is Ada", 1_000)
            listOf("later one", "later two", "later three", "later four").forEachIndexed { index, text ->
                harness.event(text, 2_000L + index)
            }

            harness.run("hello", GetSessionConfig(numRecentEvents = 2))

            assertFalse(
                harness.model.requests
                    .single()
                    .texts()
                    .contains("my name is Ada"),
                "a window of two events cannot keep a correction from four events ago",
            )
            assertTrue(
                harness.memoryTexts().contains("my name is Ada"),
                "the memory still has it: the window lost it from the model, not from the conversation",
            )
        }

    @Test
    fun `a failed model call keeps what was written and invents nothing`() =
        runTest {
            val harness = Harness()
            harness.model.failure = IllegalStateException("the model is down")

            assertFailsWith<IllegalStateException> {
                harness.run("hello", GetSessionConfig(numRecentEvents = 2))
            }

            assertEquals(
                listOf("hello"),
                harness.memoryTexts(),
                "the question that was asked is in the memory, and nothing else",
            )
        }

    @Test
    fun `a cancelled run keeps what was written and invents nothing`() =
        runTest {
            val harness = Harness()
            harness.model.gate = CompletableDeferred()

            val run =
                launch {
                    harness.run("hello", GetSessionConfig(numRecentEvents = 2))
                }
            harness.model.awaitRequest()
            run.cancelAndJoin()

            assertEquals(
                listOf("hello"),
                harness.memoryTexts(),
                "the question that was asked is in the memory, and nothing else",
            )
        }

    /** The runtime, the memory and the model of one run. */
    private class Harness {
        val model = ScriptedModel()
        val tool = EchoTool()
        val service = AdkSessionService()
        val key = SessionKey(AdkNames.APP, AdkNames.USER, "chat")
        val runner =
            InMemoryRunner(
                agent =
                    LlmAgent(
                        name = "agent",
                        model = model,
                        instruction = Instruction("You are a test agent."),
                        tools = listOf(tool),
                    ),
                appName = AdkNames.APP,
                sessionService = service,
            )

        /** The memory of the conversation: the session the run works on. */
        suspend fun memory(): Session = service.createSession(key)

        /** An event of the conversation, with the moment it happened. */
        suspend fun event(
            text: String,
            timestamp: Long,
        ) {
            service.appendEvent(
                memory(),
                Event(
                    author = Role.USER,
                    content = Content(role = Role.USER, parts = listOf(Part(text = text))),
                    timestamp = timestamp,
                ),
            )
        }

        /** The texts the memory holds, in order. */
        suspend fun memoryTexts(): List<String> = memory().events.map { it.contentText() }

        /** A tool call of the conversation, as the runtime would have written it. */
        suspend fun toolCallEvent(
            id: String,
            argument: String,
        ) {
            service.appendEvent(
                memory(),
                Event(
                    author = AdkNames.AGENT,
                    content =
                        Content(
                            role = Role.MODEL,
                            parts =
                                listOf(
                                    Part(
                                        functionCall =
                                            FunctionCall(
                                                id = id,
                                                name = "echo",
                                                args = mapOf("text" to argument),
                                            ),
                                    ),
                                ),
                        ),
                    timestamp = 2_000,
                ),
            )
        }

        /** The answer of a tool call, as the runtime would have written it. */
        suspend fun toolResponseEvent(
            id: String,
            argument: String,
        ) {
            service.appendEvent(
                memory(),
                Event(
                    author = AdkNames.AGENT,
                    content =
                        Content(
                            role = Role.MODEL,
                            parts =
                                listOf(
                                    Part(
                                        functionResponse =
                                            FunctionResponse(
                                                id = id,
                                                name = "echo",
                                                response = mapOf("echo" to argument),
                                            ),
                                    ),
                                ),
                        ),
                    timestamp = 3_000,
                ),
            )
        }

        suspend fun run(
            message: String,
            config: GetSessionConfig?,
        ): List<Event> =
            runner
                .runAsync(
                    userId = key.userId,
                    sessionId = requireNotNull(key.id),
                    newMessage = Content.fromText(Role.USER, message),
                    runConfig = RunConfig(sessionLoadConfig = config),
                ).toList()
    }

    /** A model that answers a script and records every request it was given. */
    private class ScriptedModel : Model {
        override val name: String = "scripted-model"
        val requests = mutableListOf<LlmRequest>()
        var failure: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null
        private val script = mutableListOf<LlmResponse>()
        private val called = CompletableDeferred<Unit>()

        fun script(response: LlmResponse) {
            script += response
        }

        suspend fun awaitRequest() {
            called.await()
        }

        override fun generateContent(
            request: LlmRequest,
            stream: Boolean,
        ): Flow<LlmResponse> {
            requests += request
            if (called.isCompleted.not()) called.complete(Unit)
            failure?.let { throw it }
            return flow {
                gate?.await()
                emit(if (script.isEmpty()) modelText("done") else script.removeAt(0))
            }
        }
    }

    /** A tool that answers with the text it was given. */
    private class EchoTool :
        BaseTool(
            name = "echo",
            description = "Echoes the text it is given.",
        ) {
        val calls = mutableListOf<String>()

        /** The state the tool saw on each call: the state of the session the run works on. */
        val seenState = mutableListOf<Any?>()

        /** The state the tool writes on each call. */
        var writes: Map<String, Any> = emptyMap()

        override fun declaration(): FunctionDeclaration =
            FunctionDeclaration(
                name = name,
                description = description,
                parameters =
                    Schema(
                        type = Type.OBJECT,
                        properties = mapOf("text" to Schema(type = Type.STRING)),
                        required = listOf("text"),
                    ),
            )

        override suspend fun run(
            context: ToolContext,
            args: Map<String, Any?>,
        ): Any {
            val text = args["text"]?.toString().orEmpty()
            calls += text
            seenState += context.state["kept"]
            writes.forEach { (key, value) -> context.actions.stateDelta[key] = value }
            return mapOf("echo" to text)
        }
    }

    /** The texts of the request, in the order the model received them. */
    private fun LlmRequest.texts(): List<String> = contents.flatMap { it.parts }.mapNotNull { it.text }

    /** The parts of the request, in the order the model received them. */
    private fun LlmRequest.parts(): List<Part> = contents.flatMap { it.parts }
}

/** A model answer that is only text. */
private fun modelText(body: String): LlmResponse =
    LlmResponse(content = Content(role = Role.MODEL, parts = listOf(Part(text = body))))

/** A model answer that calls a tool. */
private fun callTo(
    name: String,
    argument: String,
    id: String = "call-1",
): LlmResponse =
    LlmResponse(
        content =
            Content(
                role = Role.MODEL,
                parts =
                    listOf(
                        Part(
                            functionCall =
                                FunctionCall(
                                    id = id,
                                    name = name,
                                    args = mapOf("text" to argument),
                                ),
                        ),
                    ),
            ),
    )
