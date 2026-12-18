package com.singularity.todo.spike.adk

import com.google.adk.kt.agents.LlmAgent
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The ADK runtime, seen from the app's own contracts.
 *
 * Every case here runs without a network and without a credential: the transport is scripted, and
 * the tools are the app's own contract with the behaviour a case needs.
 */
@Tag("fast")
class AdkSpikeAgentRunTest {
    @Test
    fun `the text of a turn arrives as deltas, in order and once`() =
        runTest {
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.TextDelta("Hel"),
                            ModelStreamFrame.TextDelta("lo"),
                        ),
                    ),
                )

            val events = AdkTextGen({ spikeAgent(emptyList(), port) }).streamChat("hello").toList()

            val deltas = events.filterIsInstance<AgentEvent.TextDelta>()
            assertEquals(listOf("Hel", "lo"), deltas.map { it.text })
            assertEquals("Hello", deltas.joinToString("") { it.text })
            assertEquals(1, events.count { it == AgentEvent.TurnCompleted })
        }

    @Test
    fun `a tool call is reported as running, then as completed, and the tool really ran`() =
        runTest {
            val tool = SpikeTool("read_task", "reads a task") { "{\"found\":true}" }
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "read_task",
                                arguments = "{\"value\":\"7\"}",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("done")),
                    ),
                )

            val events = AdkTextGen({ spikeAgent(listOf(tool), port) }).streamChat("go").toList()

            val calls = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals(listOf(ToolCallStatus.RUNNING, ToolCallStatus.COMPLETED), calls.map { it.status })
            assertEquals(listOf("read_task", "read_task"), calls.map { it.name })
            assertEquals(1, tool.calls)
            assertEquals("{\"value\":\"7\"}", tool.arguments.single().toString())
        }

    @Test
    fun `a turn that is cancelled while the model is producing ends without a completion`() =
        runTest {
            val events = mutableListOf<AgentEvent>()
            val job =
                launch {
                    AdkTextGen({ spikeAgent(emptyList(), SilentCompletionPort()) })
                        .streamChat("go")
                        .collect { events += it }
                }
            delay(200)
            job.cancelAndJoin()

            assertFalse(events.any { it == AgentEvent.TurnCompleted })
        }

    @Test
    fun `a turn that is cancelled while a tool is running stops the tool and the turn`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val tool =
                SpikeTool("slow_tool", "never ends") {
                    started.complete(Unit)
                    awaitCancellation()
                }
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "slow_tool",
                                arguments = "{}",
                            ),
                        ),
                    ),
                )
            val events = mutableListOf<AgentEvent>()
            val job =
                launch {
                    AdkTextGen({ spikeAgent(listOf(tool), port) })
                        .streamChat("go")
                        .collect { events += it }
                }
            started.await()
            job.cancelAndJoin()

            assertFalse(events.any { it == AgentEvent.TurnCompleted })
            assertEquals(1, tool.calls)
        }

    @Test
    fun `a failing tool is reported to the model as an error, and the turn goes on`() =
        runTest {
            val tool = SpikeTool("read_task", "reads a task") { throw IllegalStateException("the store is gone") }
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "read_task",
                                arguments = "{}",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("I could not read it")),
                    ),
                )

            val events = AdkTextGen({ spikeAgent(listOf(tool), port) }).streamChat("go").toList()

            val calls = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals(listOf(ToolCallStatus.RUNNING, ToolCallStatus.FAILED), calls.map { it.status })

            val told =
                port.requests[1]
                    .messages
                    .filterIsInstance<ChatMessage.ToolResult>()
                    .single()
            assertTrue(told.isError, "the model was not told that the tool failed")
            assertTrue(told.content.contains("The tool failed"), "the failure was not reported: ${told.content}")
        }

    @Test
    fun `a tool that is called with arguments it cannot read fails, and does not run another tool`() =
        runTest {
            val broken =
                SpikeTool("read_task", "reads a task") { arguments ->
                    val value =
                        (arguments as JsonObject)["value"]
                            ?: throw IllegalArgumentException("the argument 'value' is missing")
                    value.toString()
                }
            val other = SpikeTool("read_note", "reads a note") { "never reached either" }
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "read_task",
                                arguments = "{}",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("stopped")),
                    ),
                )

            val events = AdkTextGen({ spikeAgent(listOf(broken, other), port) }).streamChat("go").toList()

            val calls = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
            assertEquals(listOf("read_task", "read_task"), calls.map { it.name })
            assertEquals(0, other.calls, "a failed call reached another tool")
        }

    @Test
    fun `the model of a turn is resolved for every model call, so a profile switch mid-turn is seen`() =
        runTest {
            val tool = SpikeTool("read_task", "reads a task") { "{\"found\":true}" }
            val port =
                ScriptedCompletionPort(
                    listOf(
                        listOf(
                            ModelStreamFrame.ToolCallComplete(
                                id = "call-1",
                                name = "read_task",
                                arguments = "{}",
                            ),
                        ),
                        listOf(ModelStreamFrame.TextDelta("done")),
                    ),
                )

            // The model is resolved per model call, the way the app resolves its own settings and
            // its key: the active profile and the settings can change while a turn is running, and
            // a model captured in a singleton is a model the user cannot change.
            var model = ModelId(provider = "openai", model = "first")
            val resolutions = mutableListOf<ModelId>()
            val agent =
                LlmAgent(
                    name = "spike",
                    model =
                        AdkModelBridge(
                            name = "resolved",
                            completion = port,
                            resolveModel = {
                                resolutions += model
                                model
                            },
                        ),
                    tools = listOf(AdkToolBridge(tool)),
                )

            val events = AdkTextGen({ agent }).streamChat("go").toList()

            // Two model calls in one turn: the one that asked for the tool, and the one that
            // answered after it.
            assertEquals(2, resolutions.size, "the model was resolved once for the whole turn: $resolutions")
            assertEquals(listOf("first", "first"), resolutions.map { it.model })
            assertTrue(events.any { it == AgentEvent.TurnCompleted })
        }

    @Test
    fun `the model of a run is resolved per call, so a run cannot keep a model it no longer has`() =
        runTest {
            val port = ScriptedCompletionPort(listOf(listOf(ModelStreamFrame.TextDelta("a"))))
            var model = ModelId(provider = "openai", model = "first")
            val agent =
                LlmAgent(
                    name = "spike",
                    model =
                        AdkModelBridge(
                            name = "resolved",
                            completion = port,
                            resolveModel = { model },
                        ),
                )
            val gen = AdkTextGen({ agent })

            gen.streamChat("one").toList()
            model = ModelId(provider = "ollama", model = "second")
            gen.streamChat("two").toList()

            assertEquals(listOf("first", "second"), port.requests.map { it.model.model })
            assertEquals(listOf("openai", "ollama"), port.requests.map { it.model.provider })
        }
}
