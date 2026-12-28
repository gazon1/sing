package com.singularity.todo.feature.ai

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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The toolbox the in-app ADK agent is given on the JVM.
 *
 * ## The one question this asks
 *
 * Does the JVM wiring assemble the surface the catalogue declares? The catalogue is the
 * app's own and lives in `commonMain`, so it is the same list on both platforms: the JVM
 * wiring and the Android wiring are each compared with it, and the two are equal to each
 * other because they are equal to it. The Android half is `AdkToolSetWiringTest` in
 * `androidHostTest` -- a tool wired on one platform and forgotten on the other is invisible
 * to any check that reads only one of them.
 *
 * ## What is compared, and what is not
 *
 * The comparison is by *class*, not by name: the app wires the implementation the
 * catalogue declares. A name is a label, and a wiring that answered a name with another
 * class would keep every name-based check green.
 *
 * Nothing else is asked here. What a tool does is proved where the tool is driven
 * (`AdkToolProposalBoundaryTest` for the proposal-gated ones, `AdkToolFailureBoundaryTest`
 * for the failures), and the behaviour of the catalogue's own entries is proved by the
 * catalogue's own tests.
 */
@Tag("fast")
class AdkToolSurfaceParityTest {
    @Test
    fun `the JVM wiring assembles the surface the catalogue declares`() =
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
     * Every tool that writes without a proposal says why.
     *
     * The catalogue names the tools that write directly, and each of them has to say why
     * it sits outside the pipeline. A tool added without choosing would not compile; a
     * tool re-classified as an exception without a reason fails here.
     */
    @Test
    fun `every tool that writes directly says why`() {
        for (entry in catalog) {
            if (entry.writeBehavior == WriteBehavior.DIRECT_WRITE_EXCEPTION) {
                assertTrue(
                    !entry.exceptionReason.isNullOrBlank(),
                    "${entry.name} writes directly and says nothing about why",
                )
            } else {
                assertEquals(
                    null,
                    entry.exceptionReason,
                    "${entry.name} is ${entry.writeBehavior} and still carries an exception reason",
                )
            }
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
        val toolbox = productionToolbox(module { })
        try {
            block(toolbox.tools)
        } finally {
            runCatchingCancellable { toolbox.close() }
        }
    }
}
