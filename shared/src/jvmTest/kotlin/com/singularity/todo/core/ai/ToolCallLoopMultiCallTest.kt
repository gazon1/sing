package com.singularity.todo.core.ai

import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The rounds that hold more than one call.
 *
 * One call in one round is the easy case: there is one answer to give and one answer to
 * give it to. A round with several calls is where the loop can lose something — a call
 * that never runs, an answer that belongs to another call, a failure that swallows the
 * calls around it, an id that two calls share.
 *
 * The model of these tests answers with several calls at once, and the questions are the
 * ones the model would ask afterwards: did every call run, in which order, and did every
 * answer reach me with the id of the call it belongs to?
 */
@Tag("fast")
class ToolCallLoopMultiCallTest {
    @Serializable
    data class CallInput(val value: String = "")

    /**
     * A tool that writes down that it ran, and in which order.
     *
     * The log is shared by the tools of one test: the order of a whole round is one list,
     * and a list per tool cannot say in which order the tools of the round ran.
     */
    class LoggedTool(name: String, private val log: MutableList<String>) :
        JsonTool<CallInput>(CallInput.serializer(), name, "Records the call in a shared log.") {
        val calls = mutableListOf<CallInput>()

        override suspend fun execute(args: CallInput): String {
            calls += args
            log += "$name(${args.value})"
            return "answered:${args.value}"
        }
    }

    /**
     * A model that says what it was scripted to say, one round at a time.
     *
     * It keeps the conversations it was given: what the model saw in the second round is
     * the only place the answers of the first round can be shown to have arrived.
     */
    class ScriptedModel(private val rounds: List<List<ModelStreamFrame>>) {
        val conversations = mutableListOf<List<ChatMessage>>()

        @Suppress("UnusedParameter")
        fun stream(
            messages: List<ChatMessage>,
            definitions: List<ToolDefinition>,
        ): Flow<ModelStreamFrame> {
            conversations += messages
            val index = conversations.size - 1
            return flowOf(*rounds.getOrElse(index) { emptyList() }.toTypedArray())
        }
    }

    private fun initialMessages(): List<ChatMessage> =
        listOf(
            ChatMessage.System("You are an assistant."),
            ChatMessage.User("What did I say?"),
        )

    /** The answers the model was shown for the calls of the round before it. */
    private fun resultsSeenIn(conversation: List<ChatMessage>): List<ChatMessage.ToolResult> =
        conversation.filterIsInstance<ChatMessage.ToolResult>()

    @Test
    fun `several calls in one answer all run, in the order the model made them`() =
        runTest {
            val log = mutableListOf<String>()
            val first = LoggedTool("first", log)
            val second = LoggedTool("second", log)
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "first",
                                arguments = """{"value":"one"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "second",
                                arguments = """{"value":"two"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-3",
                                name = "first",
                                arguments = """{"value":"three"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("All three done.")),
                    ),
                )

            ToolCallLoop(tools = listOf(first, second))
                .run(initialMessages(), model::stream)
                .toList()

            assertEquals(
                listOf("first(one)", "second(two)", "first(three)"),
                log,
                "the calls ran in the order the model made them",
            )

            val results = resultsSeenIn(model.conversations[1])
            assertEquals(listOf("call-1", "call-2", "call-3"), results.map { it.callId })
            assertEquals(listOf("first", "second", "first"), results.map { it.toolName })
            assertEquals(
                listOf("answered:one", "answered:two", "answered:three"),
                results.map { it.content },
                "every call was answered with the answer of its own call",
            )
        }

    @Test
    fun `the same tool called twice in one round runs twice, and the answers are not mixed`() =
        runTest {
            val log = mutableListOf<String>()
            val tool = LoggedTool("echo", log)
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "echo",
                                arguments = """{"value":"same"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "echo",
                                arguments = """{"value":"same"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-3",
                                name = "echo",
                                arguments = """{"value":"other"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("All three done.")),
                    ),
                )

            ToolCallLoop(tools = listOf(tool))
                .run(initialMessages(), model::stream)
                .toList()

            assertEquals(
                listOf(CallInput("same"), CallInput("same"), CallInput("other")),
                tool.calls,
                "the same arguments twice are two calls, not one",
            )
            assertEquals(listOf("echo(same)", "echo(same)", "echo(other)"), log)

            val results = resultsSeenIn(model.conversations[1])
            assertEquals(3, results.size, "every call of the round is answered")
            assertEquals(listOf("call-1", "call-2", "call-3"), results.map { it.callId })
            assertEquals(
                listOf("answered:same", "answered:same", "answered:other"),
                results.map { it.content },
                "the answers were not mixed between the calls",
            )
        }

    @Test
    fun `a failing call does not cost the calls around it their answer`() =
        runTest {
            val log = mutableListOf<String>()
            val working = LoggedTool("working", log)
            val failing =
                object : JsonTool<CallInput>(CallInput.serializer(), "failing", "Always fails.") {
                    override suspend fun execute(args: CallInput): String {
                        log += "failing(${args.value})"
                        error("no")
                    }
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "working",
                                arguments = """{"value":"one"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "failing",
                                arguments = """{"value":"two"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-3",
                                name = "working",
                                arguments = """{"value":"three"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("Two worked, one did not.")),
                    ),
                )

            ToolCallLoop(tools = listOf(working, failing))
                .run(initialMessages(), model::stream)
                .toList()

            assertEquals(
                listOf("working(one)", "failing(two)", "working(three)"),
                log,
                "the calls around the failing one still ran",
            )

            val results = resultsSeenIn(model.conversations[1])
            assertEquals(3, results.size, "every call of the round is answered")
            assertEquals(listOf("call-1", "call-2", "call-3"), results.map { it.callId })
            assertEquals(
                listOf(false, true, false),
                results.map { it.isError },
                "the failure belongs to the call that failed, and to it alone",
            )
            assertTrue(
                results[1].content.contains("no"),
                "the model is told what failed: ${results[1].content}",
            )
            assertTrue(!results[0].isError && !results[2].isError, "the calls that worked are not failures")
        }

    @Test
    fun `a cancelled call stops the round and never becomes a failed tool`() =
        runTest {
            val log = mutableListOf<String>()
            val cancelling =
                object : JsonTool<CallInput>(CallInput.serializer(), "cancelling", "Cancels.") {
                    override suspend fun execute(args: CallInput): String {
                        log += "cancelling"
                        throw CancellationException("gone")
                    }
                }
            val after = LoggedTool("after", log)
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "cancelling",
                                arguments = "{}",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "after",
                                arguments = """{"value":"never"}""",
                            ),
                        ),
                    ),
                )

            val events = mutableListOf<AgentEvent>()
            assertFailsWith<CancellationException> {
                ToolCallLoop(tools = listOf(cancelling, after))
                    .run(initialMessages(), model::stream)
                    .onEach { events += it }
                    .toList()
            }

            assertEquals(
                listOf("cancelling"),
                log,
                "the calls after the cancelled one did not run",
            )
            assertTrue(
                events.none { it is AgentEvent.TurnCompleted },
                "a cancelled turn does not end as a finished one: $events",
            )
            assertTrue(
                events.filterIsInstance<AgentEvent.ToolCallUpdated>().none { it.status == ToolCallStatus.FAILED },
                "a cancellation is not a failed tool: $events",
            )
            assertEquals(
                1,
                model.conversations.size,
                "the model was never shown the outcome of a cancelled call",
            )
            assertTrue(
                model.conversations[0].none { it is ChatMessage.ToolResult },
                "a cancellation is not an answer the model can read",
            )
        }

    @Test
    fun `every call of a round is announced as running before it runs, and finished once`() =
        runTest {
            val timeline = mutableListOf<String>()
            val tool =
                object : JsonTool<CallInput>(CallInput.serializer(), "echo", "Records the call.") {
                    override suspend fun execute(args: CallInput): String {
                        timeline += "run:${args.value}"
                        return "answered:${args.value}"
                    }
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.TextDelta("Working on it. "),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "echo",
                                arguments = """{"value":"one"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "echo",
                                arguments = """{"value":"two"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("All done.")),
                    ),
                )

            val events = mutableListOf<AgentEvent>()
            ToolCallLoop(tools = listOf(tool))
                .run(initialMessages(), model::stream)
                .onEach { event ->
                    events += event
                    timeline += describe(event)
                }.toList()

            // The timeline mixes what the loop announced with what the tools did, so the
            // order of the two is the order the reader saw.
            assertEquals(
                listOf(
                    "text:Working on it. ",
                    "call-1:RUNNING",
                    "run:one",
                    "call-1:COMPLETED",
                    "call-2:RUNNING",
                    "run:two",
                    "call-2:COMPLETED",
                    "text:All done.",
                    "turn-completed",
                ),
                timeline,
                "every call was announced as running before it ran, and the text kept its order",
            )

            val updates = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals(
                listOf(
                    "call-1" to ToolCallStatus.RUNNING,
                    "call-1" to ToolCallStatus.COMPLETED,
                    "call-2" to ToolCallStatus.RUNNING,
                    "call-2" to ToolCallStatus.COMPLETED,
                ),
                updates.map { it.id to it.status },
                "the events of the calls of one round are not lost: $updates",
            )
            assertTrue(
                updates.all { it.name == "echo" },
                "every update names the tool it is about: $updates",
            )
        }

    @Test
    fun `a call without an id gets one of its own, and the rounds do not share it`() =
        runTest {
            val log = mutableListOf<String>()
            val tool = LoggedTool("echo", log)
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = null,
                                name = "echo",
                                arguments = """{"value":"one"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = null,
                                name = "echo",
                                arguments = """{"value":"two"}""",
                            ),
                        ),
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = null,
                                name = "echo",
                                arguments = """{"value":"three"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("Done.")),
                    ),
                )

            ToolCallLoop(tools = listOf(tool))
                .run(initialMessages(), model::stream)
                .toList()

            val firstRound = model.conversations[1]
            val secondRound = model.conversations[2]
            val firstIds = resultsSeenIn(firstRound).map { it.callId }
            val secondIds = resultsSeenIn(secondRound).takeLast(1).map { it.callId }

            assertEquals(2, firstIds.size, "both calls of the round are answered")
            assertEquals(1, secondIds.size, "the call of the second round is answered")
            assertEquals(2, firstIds.distinct().size, "the calls of one round do not share an id: $firstIds")
            assertTrue(
                firstIds.none { it in secondIds },
                "the rounds do not share an id: $firstIds and $secondIds",
            )

            // The id of an answer is the id of the call it belongs to, whatever the id is.
            val firstAssistant = firstRound.filterIsInstance<ChatMessage.Assistant>().single()
            assertEquals(firstIds, firstAssistant.toolCalls.map { it.id })
            val secondAssistant = secondRound.filterIsInstance<ChatMessage.Assistant>().last()
            assertEquals(secondIds, secondAssistant.toolCalls.map { it.id })
        }

    /** An event as a line of the timeline. */
    private fun describe(event: AgentEvent): String =
        when (event) {
            is AgentEvent.TextDelta -> "text:${event.text}"
            is AgentEvent.ToolCallUpdated -> "${event.id}:${event.status}"
            is AgentEvent.PlanUpdated -> "plan"
            AgentEvent.TurnCompleted -> "turn-completed"
        }
}
