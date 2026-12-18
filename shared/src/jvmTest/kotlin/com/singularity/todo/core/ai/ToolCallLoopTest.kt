package com.singularity.todo.core.ai

import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The chat turn, tested through the questions the turn has to answer honestly.
 *
 * The loop is the part of the chat that decides whether the model can reach the user's data
 * at all. Before it existed, the chat screen streamed text and the model's answer to
 * "what are my overdue tasks?" was a guess. These tests pin the three things that make it
 * more than a guess: the tool is really called, its answer really reaches the model, and a
 * model that keeps calling tools cannot hold the conversation open.
 */
@Tag("fast")
class ToolCallLoopTest {
    @Serializable
    data class EchoInput(val value: String = "")

    /**
     * A tool that says what it was told.
     *
     * It records its calls, because "the tool ran" is a claim the test has to be able to
     * check rather than infer from the conversation.
     */
    class EchoTool : JsonTool<EchoInput>(EchoInput.serializer(), NAME, "Echoes the value back.") {
        val calls = mutableListOf<EchoInput>()

        override suspend fun execute(args: EchoInput): String {
            calls += args
            return "echoed:${args.value}"
        }

        companion object {
            const val NAME = "echo"
        }
    }

    /**
     * A model that says what it was scripted to say, one round at a time.
     *
     * It keeps the conversations it was given, so a test can look at what the second round
     * actually saw — which is the only place the tool's answer can be shown to have
     * arrived.
     */
    class ScriptedModel(private val rounds: List<List<ModelStreamFrame>>) {
        val conversations = mutableListOf<List<ChatMessage>>()
        val offeredTools = mutableListOf<List<ToolDefinition>>()

        fun stream(
            messages: List<ChatMessage>,
            definitions: List<ToolDefinition>,
        ): Flow<ModelStreamFrame> {
            conversations += messages
            offeredTools += definitions
            val index = conversations.size - 1
            return flowOf(*rounds.getOrElse(index) { emptyList() }.toTypedArray())
        }
    }

    private fun initialMessages(): List<ChatMessage> =
        listOf(
            ChatMessage.System("You are an assistant."),
            ChatMessage.User("What did I say?"),
        )

    /**
     * The text of a turn, out of the activity the loop now emits.
     *
     * The loop used to emit strings; it emits events now, and the text is one kind of them.
     */
    private fun textOf(events: List<AgentEvent>): List<String> =
        events.filterIsInstance<AgentEvent.TextDelta>().map { it.text }

    @Test
    fun `a question the model answers without a tool is answered in one round`() =
        runTest {
            val model = ScriptedModel(listOf(listOf(ModelStreamFrame.TextDelta("You said hello."))))

            val text =
                textOf(
                    ToolCallLoop(tools = emptyList())
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("You said hello."), text)
            assertEquals(1, model.conversations.size)
        }

    @Test
    fun `the model may call a tool, and the tool really runs`() =
        runTest {
            val tool = EchoTool()
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.TextDelta("Let me look. "),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = EchoTool.NAME,
                                arguments = """{"value":"hello"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("You said hello.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = listOf(tool))
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("Let me look. ", "You said hello."), text)
            assertEquals(listOf(EchoInput("hello")), tool.calls)
            assertEquals(2, model.conversations.size)
        }

    @Test
    fun `the tool's answer reaches the model`() =
        runTest {
            val tool = EchoTool()
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = EchoTool.NAME,
                                arguments = """{"value":"hello"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("Done.")),
                    ),
                )

            ToolCallLoop(tools = listOf(tool))
                .run(initialMessages(), model::stream)
                .toList()

            val secondRound = model.conversations[1]

            // The model must be shown what it asked for and what came back, in the shape the
            // backends expect: an assistant turn that carries the call, and the outcome of
            // that call.
            val assistant = secondRound.filterIsInstance<ChatMessage.Assistant>().single()
            assertEquals(listOf("call-1"), assistant.toolCalls.map { it.id })

            val result = secondRound.filterIsInstance<ChatMessage.ToolResult>().single()
            assertEquals("call-1", result.callId)
            assertEquals("echoed:hello", result.content)
        }

    @Test
    fun `a call the model made but no tool answers is an error the model can read`() =
        runTest {
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "no_such_tool",
                                arguments = "{}",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("I could not do that.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = emptyList())
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("I could not do that."), text)

            val result = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>().single()
            assertTrue(result.isError, "an unknown tool is an error, not a silent success")
            assertTrue(result.content.contains("no_such_tool"), "the error names the tool that was missing")
        }

    @Test
    fun `a tool that fails does not end the conversation`() =
        runTest {
            val failing =
                object : JsonTool<EchoInput>(EchoInput.serializer(), "boom", "Always fails.") {
                    override suspend fun execute(args: EchoInput): String = throw IllegalStateException("no")
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(id = "call-1", name = "boom", arguments = "{}"),
                        ),
                        listOf(ModelStreamFrame.TextDelta("That did not work.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = listOf(failing))
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("That did not work."), text)

            val result = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>().single()
            assertTrue(result.isError, "a failed tool is an error the model can read")
        }

    @Test
    fun `a model that keeps calling tools is stopped, and the last call is still honoured`() =
        runTest {
            val tool = EchoTool()
            val call =
                ModelStreamFrame.ToolCallComplete(
                    id = "call-1",
                    name = EchoTool.NAME,
                    arguments = """{"value":"again"}""",
                )
            val model =
                ScriptedModel(
                    listOf(
                        listOf(call),
                        listOf(call),
                        listOf(ModelStreamFrame.TextDelta("I will answer now.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = listOf(tool), maxRounds = 2)
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            // Two rounds of tool calls, then a round with no tools, in which the model answers.
            assertEquals(3, model.conversations.size)
            assertEquals(2, tool.calls.size)
            assertEquals(listOf("I will answer now."), text)

            // The last round offered no tools, so the model had to answer in words.
            assertTrue(model.offeredTools[2].isEmpty(), "the final round offers no tools")
            assertEquals(1, model.offeredTools[0].size, "the first round offers the tool")
        }

    @Test
    fun `a call whose arguments do not fit the tool is told what to look at`() =
        runTest {
            val tool = EchoTool()
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            // "value" is a number, and the tool's field is a string.
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = EchoTool.NAME,
                                arguments = """{"value":7}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("I will try again.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = listOf(tool))
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("I will try again."), text)

            val result = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>().single()
            assertTrue(result.isError, "arguments that do not fit are an error")
            assertTrue(
                result.content.contains("arguments"),
                "the model is told that the arguments are what is wrong: ${result.content}",
            )
        }

    @Test
    fun `the tools the model is offered are the ones the loop was given`() =
        runTest {
            val tool = EchoTool()
            val model = ScriptedModel(listOf(listOf(ModelStreamFrame.TextDelta("hi"))))

            ToolCallLoop(tools = listOf(tool))
                .run(initialMessages(), model::stream)
                .toList()

            assertEquals(listOf(EchoTool.NAME), model.offeredTools[0].map { it.name })
        }

    /**
     * A tool that fails on purpose, next to a tool that works.
     *
     * Two tools in one round are the case where a failure can spread: a loop that stops
     * at the first failure never answers the second call, and the model waits forever
     * for a tool result that never comes.
     */
    private class BoomTool : JsonTool<EchoInput>(EchoInput.serializer(), "boom", "Always fails.") {
        override suspend fun execute(args: EchoInput): String = error("no")
    }

    @Test
    fun `several tools called in one round all run and all reach the model`() =
        runTest {
            val first = EchoTool()
            val second =
                object : JsonTool<EchoInput>(EchoInput.serializer(), "second", "The second tool.") {
                    val calls = mutableListOf<EchoInput>()

                    override suspend fun execute(args: EchoInput): String {
                        calls += args
                        return "second:${args.value}"
                    }
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = EchoTool.NAME,
                                arguments = """{"value":"one"}""",
                            ),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = "second",
                                arguments = """{"value":"two"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("Both done.")),
                    ),
                )

            ToolCallLoop(tools = listOf(first, second))
                .run(initialMessages(), model::stream)
                .toList()

            assertEquals(listOf(EchoInput("one")), first.calls)
            assertEquals(listOf(EchoInput("two")), second.calls)

            // Each call is answered with its own id, in the order the calls were made.
            val results = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>()
            assertEquals(listOf("call-1", "call-2"), results.map { it.callId })
            assertEquals(listOf("echoed:one", "second:two"), results.map { it.content })
        }

    @Test
    fun `a tool that fails does not stop the other tool of the same round`() =
        runTest {
            val working = EchoTool()
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(id = "call-1", name = "boom", arguments = "{}"),
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-2",
                                name = EchoTool.NAME,
                                arguments = """{"value":"still here"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("One of them failed.")),
                    ),
                )

            ToolCallLoop(tools = listOf(BoomTool(), working))
                .run(initialMessages(), model::stream)
                .toList()

            val results = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>()
            assertEquals(2, results.size, "both calls are answered: ${results.map { it.callId }}")
            assertTrue(results[0].isError, "the failed call is an error")
            assertTrue(!results[1].isError, "the call that worked is not")
            assertEquals(listOf(EchoInput("still here")), working.calls)
        }

    @Test
    fun `a call is announced as running before it is finished and the turn ends last`() =
        runTest {
            val tool = EchoTool()
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = EchoTool.NAME,
                                arguments = """{"value":"hello"}""",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("Done.")),
                    ),
                )

            val events =
                ToolCallLoop(tools = listOf(tool))
                    .run(initialMessages(), model::stream)
                    .toList()

            val statuses =
                events.filterIsInstance<AgentEvent.ToolCallUpdated>().map {
                    it.id to it.status
                }
            assertEquals(
                listOf("call-1" to ToolCallStatus.RUNNING, "call-1" to ToolCallStatus.COMPLETED),
                statuses,
                "the call is announced as running before it is reported as finished: $events",
            )
            assertTrue(
                events.last() is AgentEvent.TurnCompleted,
                "the turn ends last: $events",
            )
        }

    @Test
    fun `the text of the turn arrives in the order the model sent it and once each`() =
        runTest {
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.TextDelta("You "),
                            ModelStreamFrame.TextDelta("said "),
                            ModelStreamFrame.TextDelta("hello."),
                        ),
                    ),
                )

            val events =
                ToolCallLoop(tools = emptyList())
                    .run(initialMessages(), model::stream)
                    .toList()

            assertEquals(
                listOf("You ", "said ", "hello."),
                events.filterIsInstance<AgentEvent.TextDelta>().map { it.text },
            )
            assertEquals(
                listOf(
                    AgentEvent.TextDelta("You "),
                    AgentEvent.TextDelta("said "),
                    AgentEvent.TextDelta("hello."),
                    AgentEvent.TurnCompleted,
                ),
                events,
                "no event is lost and none is repeated: $events",
            )
        }

    @Test
    fun `a cancelled tool does not become a failed tool`() =
        runTest {
            val cancelling =
                object : JsonTool<EchoInput>(EchoInput.serializer(), "cancelled", "Cancels.") {
                    override suspend fun execute(args: EchoInput): String = throw CancellationException("gone")
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "cancelled",
                                arguments = "{}",
                            ),
                        ),
                    ),
                )

            // A cancellation is the caller's own doing, not a failure of the tool: it has
            // to reach the caller as a cancellation, or the caller keeps waiting for a
            // turn that was called off.
            assertFailsWith<CancellationException> {
                ToolCallLoop(tools = listOf(cancelling))
                    .run(initialMessages(), model::stream)
                    .toList()
            }

            assertEquals(
                1,
                model.conversations.size,
                "the turn was called off: the model was never asked another round",
            )
        }

    @Test
    fun `a failure of the tool is the tool's own`() =
        runTest {
            val failing =
                object : JsonTool<EchoInput>(EchoInput.serializer(), "boom", "Always fails.") {
                    override suspend fun execute(args: EchoInput): String = throw RuntimeException("the disk is full")
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(id = "call-1", name = "boom", arguments = "{}"),
                        ),
                        listOf(ModelStreamFrame.TextDelta("That did not work.")),
                    ),
                )

            val text =
                textOf(
                    ToolCallLoop(tools = listOf(failing))
                        .run(initialMessages(), model::stream)
                        .toList(),
                )

            assertEquals(listOf("That did not work."), text)
            val result = model.conversations[1].filterIsInstance<ChatMessage.ToolResult>().single()
            assertTrue(result.isError, "a failed tool is an error the model can read")
        }

    @Test
    fun `a fatal error is not turned into a tool failure`() =
        runTest {
            // A fatal error is the JVM saying that the process is in trouble. It is not
            // the tool's own failure: the round must not go on calling tools as if
            // nothing had happened, and the model must not be told that the tool merely
            // failed.
            val fatal =
                object : JsonTool<EchoInput>(EchoInput.serializer(), "fatal", "Fails fatally.") {
                    override suspend fun execute(args: EchoInput): String =
                        throw LinkageError("the tool's class went missing")
                }
            val model =
                ScriptedModel(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(id = "call-1", name = "fatal", arguments = "{}"),
                        ),
                        listOf(ModelStreamFrame.TextDelta("That did not work.")),
                    ),
                )

            assertFailsWith<LinkageError> {
                ToolCallLoop(tools = listOf(fatal))
                    .run(initialMessages(), model::stream)
                    .toList()
            }

            assertEquals(
                1,
                model.conversations.size,
                "the round went on after a fatal error: the model was asked another round",
            )
        }
}
