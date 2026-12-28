package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The toolset the agent is given: which tools exist, and which of them may be called now.
 *
 * ## Why this is a unit test
 *
 * The kill switches and the catalogue of names are the application's own: the switches
 * come from the remote configuration, the names come from the app's own tools, and the
 * rule is "a tool whose switch is off is not offered". Nothing of that rule needs a
 * runner, a model or a socket -- it needs the toolset and a provider of flags.
 *
 * The runner-level copy of the same rule is gone from `AdkRuntimeTest`: it asked ADK for
 * the tools and read the answer back, which proved ADK's own plumbing and not the app's
 * rule. What the runner lane still owns is the other half -- that ADK asks the toolset per
 * request, and that a call to a tool that is not there is answered with an error and not
 * with a result (`AdkRuntimeSmokeTest`).
 */
@Tag("fast")
class AdkToolSetTest {
    /** A tool of the app's own shape: a name, a description and a schema of arguments. */
    private class NamedTool(override val name: String) : AppTool {
        override val description: String = "Echoes the text it is given."
        override val definition: ToolDefinition =
            ToolDefinition(
                name = name,
                description = description,
                parametersJsonSchema =
                    """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
            )

        override suspend fun execute(arguments: JsonElement): String = "echoed"
    }

    /**
     * A tool whose switch is off is not offered to the model.
     *
     * The switch is read before the tools are asked for, so a tool that is switched off
     * never reaches the model: it is not named in the request, and a model that calls it
     * anyway finds nothing there.
     */
    @Test
    fun `a tool whose switch is off is not offered to the model`() =
        runTest {
            val tools = listOf(NamedTool("first"), NamedTool("second"))
            val toolSet = AdkToolSet(tools) { mapOf("first" to false) }

            val offered = toolSet.getTools(null).map { it.name }

            assertEquals(listOf("second"), offered, "a switched-off tool was offered to the model")
        }

    /**
     * A tool with no switch of its own is offered.
     *
     * The switches are a permission to switch off, not a list of permissions: a tool the
     * configuration never mentions is a tool the user never turned off.
     */
    @Test
    fun `a tool with no switch of its own is offered`() =
        runTest {
            val tools = listOf(NamedTool("first"), NamedTool("second"))
            val toolSet = AdkToolSet(tools) { mapOf("first" to true) }

            val offered = toolSet.getTools(null).map { it.name }

            assertEquals(listOf("first", "second"), offered)
        }

    /**
     * The switches are read every time the tools are asked for.
     *
     * The switches are not a snapshot taken when the agent starts: a switch that is turned
     * off while the agent is talking takes the tool away from the next request.
     */
    @Test
    fun `the switches are read every time the tools are asked for`() =
        runTest {
            val tools = listOf(NamedTool("first"), NamedTool("second"))
            var enabled = true
            val toolSet = AdkToolSet(tools) { mapOf("first" to enabled) }

            assertEquals(listOf("first", "second"), toolSet.getTools(null).map { it.name })

            enabled = false

            assertEquals(listOf("second"), toolSet.getTools(null).map { it.name })
        }

    /**
     * The catalogue names every tool, switched on or not.
     *
     * The names are what the log says when it reports a tool as switched off, and a tool
     * that is missing from the catalogue cannot be reported at all.
     */
    @Test
    fun `the catalogue names every tool, switched on or not`() =
        runTest {
            val tools = listOf(NamedTool("first"), NamedTool("second"))
            val toolSet = AdkToolSet(tools) { mapOf("first" to false) }

            assertEquals(setOf("first", "second"), toolSet.toolNames())
        }

    /**
     * The tools that are offered are the app's own tools, bridged and not restated.
     *
     * The toolset hands ADK a bridge of the app's tool, so the name the model calls is the
     * name the app wired -- and the schema the model reads is the app's own schema.
     */
    @Test
    fun `the tools that are offered are the app's own tools, bridged and not restated`() =
        runTest {
            val tool = NamedTool("first")
            val toolSet = AdkToolSet(listOf(tool)) { emptyMap() }

            val offered = toolSet.getTools(null).single()
            val declaration = offered.declaration()

            assertEquals(tool.name, declaration?.name)
            assertEquals(tool.description, declaration?.description)
            assertEquals(
                setOf("text"),
                declaration
                    ?.parameters
                    ?.properties
                    .orEmpty()
                    .keys,
                "the schema the model reads is not the schema the tool accepts",
            )
        }

    /**
     * A tool that is switched off is not in the toolbox of the agent -- and the toolbox of
     * the agent is never larger than the catalogue.
     *
     * The size is what says that switching one tool off took exactly that tool away.
     */
    @Test
    fun `switching one tool off takes exactly that tool away`() =
        runTest {
            val tools = listOf(NamedTool("first"), NamedTool("second"), NamedTool("third"))
            val toolSet = AdkToolSet(tools) { mapOf("second" to false) }

            val offered = toolSet.getTools(null).map { it.name }

            assertFalse(offered.contains("second"), "the switched-off tool is still in the toolbox")
            assertEquals(tools.size - 1, offered.size, "switching one tool off changed the toolbox by more")
            assertTrue(offered.containsAll(listOf("first", "third")))
        }
}
