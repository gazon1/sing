package com.singularity.todo.feature.ai

import com.singularity.todo.core.adk.AdkToolSet
import com.singularity.todo.core.adk.productionToolbox
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.ai.McpToolCatalog.byName
import com.singularity.todo.feature.ai.McpToolCatalog.catalog
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The toolbox the in-app ADK agent is given is the toolbox the catalogue declares.
 *
 * ## Why this is checked here
 *
 * Three lists describe the same thing: the catalogue (which tools exist and how each of
 * them writes), the DI list (which tools are wired) and the ADK toolset (which tools the
 * agent may call). The MCP server has its own parity check for the first two; this one
 * is about the third -- the agent's own door.
 *
 * The DI list is a list of `get<XTool>()` calls, so it cannot be read by a parser and has
 * to be resolved: the graph, and a place for the database to live.
 *
 * ## What is checked, and what is proved elsewhere
 *
 * The names are not enough: a name says nothing about what a tool does. So the wired
 * tools are checked against the catalogue by *class*, not by name -- the app wires the
 * implementation the catalogue declares. And the catalogue's classification of every
 * wired tool is checked here: every tool says how it writes, and every tool that writes
 * without a proposal says why.
 *
 * The behaviour of those classes is proved where it belongs: the proposal-gated tools are
 * driven through the agent in `AdkToolProposalBoundaryTest`, and the two tools that write
 * without a proposal are driven in `AdrToolsAdkBoundaryTest`. Nothing here reads a name
 * and concludes anything about what a tool does.
 *
 * ## The Android half
 *
 * The Android list is a separate file with a separate graph, and it is checked by
 * `AdkToolSetWiringTest` in `androidHostTest`. A tool wired on one platform and forgotten
 * on the other is invisible to any check that reads only one of them.
 */
@Tag("fast")
class AdkToolSurfaceParityTest {
    @Test
    fun `the tools the agent is given are the tools the catalogue declares`() =
        runTest {
            withWiredTools { tools ->
                val wired = tools.map { it.name }.sorted()
                val declared = catalog.map { it.name }.sorted()

                assertEquals(
                    declared,
                    wired,
                    "the tools wired into the agent and the tools the catalogue declares disagree: " +
                        "a declared tool that is not wired cannot be called, and a wired tool that " +
                        "nothing declares is documented nowhere",
                )
                assertEquals(
                    wired.size,
                    wired.distinct().size,
                    "two wired tools answer to the same name; the second one wins silently",
                )
            }
        }

    /**
     * The app wires the implementation the catalogue declares.
     *
     * A name is a label: it says nothing about what a tool does. A wiring that answered a
     * name with another class would keep every name-based check green, so the wiring is
     * compared with the catalogue by class -- the class is the reference, and the catalogue
     * holds it.
     */
    @Test
    fun `every wired tool is the implementation the catalogue declares`() =
        runTest {
            withWiredTools { tools ->
                for (tool in tools) {
                    val entry =
                        assertNotNull(
                            byName(tool.name),
                            "${tool.name} is wired but the catalogue does not declare it",
                        )
                    assertEquals(
                        entry.toolClass,
                        tool::class,
                        "the app wires a different implementation of ${tool.name} than the " +
                            "catalogue declares. The catalogue names the class on purpose: a " +
                            "name in a string would be a second copy of a fact that could drift.",
                    )
                }
            }
        }

    /**
     * Every wired tool says how it writes, and every exception says why.
     *
     * The classification is what makes the promise reviewable: the tools that write
     * without asking are named, and each of them has to say why it sits outside the
     * pipeline. A tool added without choosing would not compile; a tool re-classified as
     * an exception without a reason fails here.
     */
    @Test
    fun `every wired tool is classified, and every exception says why`() =
        runTest {
            withWiredTools { tools ->
                for (tool in tools) {
                    val entry =
                        assertNotNull(
                            byName(tool.name),
                            "${tool.name} is wired but the catalogue does not declare it",
                        )
                    if (entry.writeBehavior == WriteBehavior.DIRECT_WRITE_EXCEPTION) {
                        assertTrue(
                            !entry.exceptionReason.isNullOrBlank(),
                            "${tool.name} writes directly and says nothing about why",
                        )
                    } else {
                        assertEquals(
                            null,
                            entry.exceptionReason,
                            "${tool.name} is ${entry.writeBehavior} and still carries an exception reason",
                        )
                    }
                }
            }
        }

    @Test
    fun `the agent's toolset is the wired toolbox`() =
        runTest {
            withWiredTools { tools ->
                val toolSet = AdkToolSet(tools) { emptyMap() }

                val offered = toolSet.getTools(null).map { it.name }.sorted()

                assertEquals(
                    tools.map { it.name }.sorted(),
                    offered,
                    "the ADK toolset offers a different toolbox than the app wires. The agent " +
                        "would call tools the app does not know about, or miss tools it does.",
                )
            }
        }

    @Test
    fun `a tool whose switch is off is not in the agent's toolbox`() =
        runTest {
            withWiredTools { tools ->
                val name = tools.first().name
                val toolSet = AdkToolSet(tools) { mapOf(name to false) }

                val offered = toolSet.getTools(null).map { it.name }

                assertFalse(
                    offered.contains(name),
                    "$name is switched off and is still in the agent's toolbox",
                )
                assertEquals(
                    tools.size - 1,
                    offered.size,
                    "switching one tool off changed the toolbox by more than one tool",
                )
            }
        }

    /**
     * The wired list, resolved.
     *
     * The DI list cannot be parsed, so it has to be resolved -- which means the graph,
     * and a place for the database to live. The graph is the app's own; the toolbox is
     * resolved from it the way the app resolves it.
     */
    private suspend fun withWiredTools(block: suspend (List<AppTool>) -> Unit) {
        val previousName = System.getProperty("user.name")
        if (System.getProperty("user.name").isNullOrBlank()) System.setProperty("user.name", "test")
        val toolbox = productionToolbox(module { })
        try {
            block(toolbox.tools)
        } finally {
            runCatchingCancellable { toolbox.close() }
            if (previousName != null) {
                System.setProperty("user.name", previousName)
            } else {
                System.clearProperty("user.name")
            }
        }
    }
}
