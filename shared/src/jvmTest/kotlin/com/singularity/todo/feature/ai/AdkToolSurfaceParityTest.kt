package com.singularity.todo.feature.ai

import com.singularity.todo.core.adk.AdkToolSet
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.di.jvmPlatformModule
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.feature.profile.ProfileId
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.koin.dsl.koinApplication
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                val declared = McpToolCatalog.catalog.map { it.name }.sorted()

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

    @Test
    fun `the agent cannot decide a proposal`() =
        runTest {
            withWiredTools { tools ->
                val deciding =
                    tools.map { it.name }.filter { name ->
                        DECIDING_WORDS.any { word -> name.contains(word) }
                    }

                assertTrue(
                    deciding.isEmpty(),
                    "the agent is given a tool that decides a proposal: $deciding. The agent " +
                        "proposes; the user decides. A tool that applies, confirms, rejects or " +
                        "accepts a change would let the agent write to the user's data without them.",
                )
            }
        }

    /**
     * The wired list, resolved.
     *
     * The DI list cannot be parsed, so it has to be resolved -- which means the graph,
     * and a place for the database to live.
     */
    private suspend fun withWiredTools(block: suspend (List<AppTool>) -> Unit) {
        val home = createTempDirectory("adk-surface-parity").toFile()
        val previousName = System.getProperty("user.name")
        if (System.getProperty("user.name").isNullOrBlank()) System.setProperty("user.name", "test")
        val app =
            koinApplication {
                modules(
                    listOf(jvmPlatformModule(File(home, "app")), coreLoggingModule()) +
                        domainModule(ProfileId.fromString("ai-agent")),
                )
            }
        try {
            block(app.koin.get())
        } finally {
            runCatchingCancellable { app.close() }
            if (previousName != null) {
                System.setProperty("user.name", previousName)
            } else {
                System.clearProperty("user.name")
            }
        }
    }

    private companion object {
        /**
         * The words a tool that decides a proposal would carry in its name.
         *
         * The check is by name, and it says so: it cannot see what a tool does, only what
         * it is called. It closes the gap the behavioural tests cannot -- a tool that
         * applied a proposal would be caught here even if nothing drove it.
         */
        val DECIDING_WORDS = listOf("apply", "confirm", "reject", "accept", "decide")
    }
}
