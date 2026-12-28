package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The agent's path to a tool, proved once with a real runner.
 *
 * ## What this lane is for
 *
 * The promises about the user's data are proved without a runtime -- the tools are called
 * directly, and the decisions are proved on the use case that applies a proposal. What is
 * left is the path between the model and the tool, and the path is ADK's: the agent asks
 * for a call, ADK's own runner dispatches it through the app's own [AdkToolSet], and the
 * app's own [AdkToolBridge] hands it to the app's own tool.
 *
 * A compatibility check is what a runtime is for: the adapter works with the runtime it
 * was written for. So this lane is deliberately small -- one successful call, the arguments
 * on their way, a failure at the boundary, a cancellation at the boundary, and the kill
 * switch that is read per request. Everything else about the tools is proved where the
 * tools are.
 */
@Tag("fast")
class AdkRuntimeSmokeTest {
    /** A tool that records what it was called with. */
    private class RecordingTool : AppTool {
        override val name: String = "echo_task"
        override val description: String = "Echoes the text it is given."
        override val definition: ToolDefinition =
            ToolDefinition(
                name = name,
                description = description,
                parametersJsonSchema =
                    """{"type":"object","properties":{"text":{"type":"string"},"count":{"type":"integer"}},"required":["text"]}""",
            )

        /** The arguments the tool was called with, as the tool read them. */
        var seen: JsonElement? = null

        override suspend fun execute(arguments: JsonElement): String {
            seen = arguments
            return "echoed"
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

    /**
     * A tool the agent can call reaches the tool, and its result comes back.
     *
     * The whole path, once: the app's own tool, resolved from the app's own graph, called
     * through the app's own toolset and bridge, and the answer the model gets back.
     */
    @Test
    fun `a tool the agent calls reaches the tool and answers with its result`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.rows(Entity.TASKS)

                val run = runAdkToolCall(tool, mapOf("title" to "Buy milk"))

                assertNull(run.failure, "the run failed: ${run.failure?.message}")
                assertTrue(
                    run.events.any { event -> event.calledTool(tool.name) },
                    "the run did not reach the tool",
                )
                val answer =
                    assertNotNull(
                        run.events.answerFor(tool.name),
                        "the call was never answered",
                    )
                assertTrue(
                    answer.carriesResult(),
                    "the call was not answered with the tool's result: ${answer.response}",
                )
                assertEquals(
                    1,
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .size,
                    "the tool proposed nothing; the user is never told about the change",
                )
                assertEquals(
                    before,
                    world.rows(Entity.TASKS),
                    "the agent's path to the tool wrote the user's data",
                )
            }
        }

    /**
     * The arguments the model sends reach the tool as the tool's own JSON.
     *
     * The bridge turns ADK's plain map into the JSON the app's tools read. A value that
     * changes its shape on the way -- a number that arrives as a string, a list that
     * arrives as text -- is a value the tool reads wrongly, and the tool cannot tell: it
     * reads what it is given.
     */
    @Test
    fun `the arguments the model sends reach the tool as the tool's own JSON`() =
        runTest {
            val tool = RecordingTool()

            val run =
                runAdkToolCall(
                    tool,
                    mapOf("text" to "Buy milk", "count" to 3),
                )

            assertNull(run.failure, "the run failed: ${run.failure?.message}")
            val seen =
                assertNotNull(
                    tool.seen,
                    "the tool was never called; the arguments never arrived",
                ).jsonObject
            assertEquals(
                "Buy milk",
                seen["text"]?.jsonPrimitive?.contentOrNull,
                "the text arrived as something else",
            )
            assertEquals(
                3L,
                seen["count"]?.jsonPrimitive?.longOrNull,
                "the number arrived as something else: a number that turns into a string is a " +
                    "number the tool reads wrongly",
            )
        }

    /**
     * A failed call is answered with the app's own wording, and changes nothing.
     *
     * What a failed call looks like to the model is ADK's callback, and the app's own
     * [AdkToolErrorHandler] is what fills it. A failed call that is answered with a result
     * would tell the model the change was proposed -- and a change nobody proposed is a
     * write.
     */
    @Test
    fun `a failed call is answered with the app's own error wording`() =
        runTest {
            val tool = FailingTool()

            val run = runAdkToolCall(tool, mapOf("text" to "Buy milk"))

            assertNull(
                run.failure,
                "the run failed: ${run.failure?.message}. A failed tool call is an answer to " +
                    "the model, not the end of the run.",
            )
            val answer =
                assertNotNull(
                    run.events.answerFor(tool.name),
                    "the failed call was never answered; the failure was swallowed",
                )
            assertFalse(
                answer.carriesResult(),
                "the failed call carried the tool's result: ${answer.response}",
            )
            assertTrue(
                answer.response["error"]?.toString()?.contains("the tool is broken") == true,
                "the failure was not worded by the app's own handler: ${answer.response}",
            )
        }

    /**
     * A cancelled run leaves the user's data and the proposals as they were.
     *
     * The cancellation arrives while the tool stands at its work -- the one moment where
     * something could have been written and left half written.
     */
    @Test
    fun `a cancelled run leaves nothing behind`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.rows(Entity.TASKS)
                val atTheWrite = CompletableDeferred<Unit>()
                world.proposals.beforeSave = {
                    atTheWrite.complete(Unit)
                    awaitCancellation()
                }
                val outcome = CompletableDeferred<Throwable?>()

                val run =
                    launch {
                        val failure =
                            try {
                                runAdkToolCall(tool, mapOf("title" to "Buy milk"))
                                null
                            } catch (cancelled: CancellationException) {
                                cancelled
                            }
                        outcome.complete(failure)
                    }

                atTheWrite.await()
                run.cancelAndJoin()

                val failure = outcome.await()
                assertTrue(
                    failure is CancellationException,
                    "the cancelled run ended with $failure instead of a cancellation",
                )
                assertEquals(
                    before,
                    world.rows(Entity.TASKS),
                    "the cancelled run changed the user's data",
                )
                assertTrue(
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .isEmpty(),
                    "the cancelled run left a proposal behind; the user was never asked",
                )
            }
        }

    /**
     * A tool whose switch is off is not offered to the model at all.
     *
     * The switch is read before the tools are asked for, so a tool that is switched off
     * never reaches the model: it is not named in the request, and a model that calls it
     * anyway finds nothing there.
     */
    @Test
    fun `a tool whose switch is off is not offered to the model`() =
        runTest {
            val tool = RecordingTool()

            val run =
                runAdkSession(
                    toolbox = listOf(tool),
                    script =
                        listOf(
                            toolCall(tool.name, mapOf("text" to "First"), id = "call-1"),
                            doneAnswer(),
                        ),
                    flags = { mapOf(tool.name to false) },
                )

            assertNull(run.failure, "the run failed: ${run.failure?.message}")
            assertFalse(
                run.model.requests
                    .first()
                    .contains(tool.name),
                "the switched-off tool was offered to the model: ${run.model.requests.first()}",
            )
            val answer = run.events.answerFor(tool.name, id = "call-1")
            assertNotNull(answer, "the run did not answer the call at all")
            assertTrue(
                answer.response.containsKey("error"),
                "the call to the switched-off tool was answered with a result: the tool ran " +
                    "although its switch was off",
            )
            assertNull(tool.seen, "the switched-off tool ran")
        }

    /**
     * A switch turned off between two requests is read on the next one.
     *
     * The switches are not a snapshot taken when the agent starts: they are read every
     * time the tools are asked for. So a switch that is turned off while the agent is
     * talking takes the tool away from the next request -- and a model that calls it
     * anyway reaches nothing.
     */
    @Test
    fun `a switch turned off between two requests is read on the next one`() =
        runTest {
            val tool = RecordingTool()
            var enabled = true

            val run =
                runAdkSession(
                    toolbox = listOf(tool),
                    script =
                        listOf(
                            toolCall(tool.name, mapOf("text" to "First"), id = "call-1"),
                            toolCall(tool.name, mapOf("text" to "Second"), id = "call-2"),
                            doneAnswer(),
                        ),
                    flags = { mapOf(tool.name to enabled) },
                    // The switch is turned off once the first request was answered: the
                    // next request is the one that has to see it.
                    onRequest = { request -> if (request == 1) enabled = false },
                )

            assertNull(run.failure, "the run failed: ${run.failure?.message}")
            assertTrue(
                run.model.requests.size >= 2,
                "the agent asked only once; there was no second request to read the switch",
            )
            assertTrue(
                run.model.requests
                    .first()
                    .contains(tool.name),
                "the first request did not carry ${tool.name}; the switch was off before the " +
                    "agent ever saw the tool",
            )
            assertFalse(
                run.model.requests[1].contains(tool.name),
                "the second request still carried ${tool.name}, although the switch was off. " +
                    "The switches are read per request, so a switch turned off in between " +
                    "takes the tool away from the next request.",
            )
            assertEquals(
                "First",
                tool.seen
                    ?.jsonObject
                    ?.get("text")
                    ?.jsonPrimitive
                    ?.contentOrNull,
                "the switched-off tool was called by the second request; the switch was off",
            )
            val second = run.events.answerFor(tool.name, id = "call-2")
            assertNotNull(second, "the run did not answer the second call at all")
            assertTrue(
                second.response.containsKey("error"),
                "the call to the switched-off tool was answered with a result: the tool ran " +
                    "although its switch was off",
            )
        }
}
