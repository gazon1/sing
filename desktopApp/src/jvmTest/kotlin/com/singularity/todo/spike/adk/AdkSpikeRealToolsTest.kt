package com.singularity.todo.spike.adk

import com.google.adk.kt.types.Type
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.di.coreLoggingModule
import com.singularity.todo.core.di.domainModule
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ToolCallStatus
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.test.helpers.testPlatformModule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The app's own tools, driven by ADK.
 *
 * The tools here are the ones the application really wires — resolved from the app's own graph —
 * so the spike proves two things at once: that the adapter carries the app's schemas and the
 * app's write policy, and that a tool which writes still only proposes.
 */
@Tag("fast")
class AdkSpikeRealToolsTest {
    @Test
    fun `the adapter carries the app's own schema and the app's own write policy`() =
        runTest {
            val app = appGraph()
            try {
                val tools: List<AppTool> = app.koin.get()
                val readOnly = tools.first { it.name == "get_task" }
                val proposal = tools.first { it.name == "create_task" }

                // The catalogue keeps saying how each tool writes; the adapter does not change it.
                assertEquals(
                    WriteBehavior.READ_ONLY,
                    McpToolCatalog.catalog.first { it.name == readOnly.name }.writeBehavior,
                )
                assertEquals(
                    WriteBehavior.PROPOSAL_WRITE,
                    McpToolCatalog.catalog.first { it.name == proposal.name }.writeBehavior,
                )

                // The schema the model is shown is the app's own schema, not a second copy.
                val declaration = AdkToolBridge(readOnly).declaration()
                assertEquals(readOnly.name, declaration.name)
                assertEquals(readOnly.description, declaration.description)
                assertEquals(
                    "object",
                    declaration.parameters
                        ?.type
                        ?.name
                        ?.lowercase(),
                )
                assertTrue(
                    declaration.parameters?.properties?.containsKey("taskId") == true,
                    "the adapter lost the app's own argument schema: ${declaration.parameters}",
                )

                // A real tool's own schema crosses whole: a nullable argument keeps its `anyOf`,
                // and an integer keeps the bounds its serializer enforces.
                val createProperties =
                    assertNotNull(assertNotNull(AdkToolBridge(proposal).declaration()).parameters).properties
                val description = assertNotNull(assertNotNull(createProperties)["description"])
                assertTrue(
                    assertNotNull(description.anyOf).any { it.type == Type.NULL },
                    "a nullable argument lost its null branch: $description",
                )

                val search = tools.first { it.name == "search_tasks" }
                val limit =
                    assertNotNull(
                        assertNotNull(assertNotNull(AdkToolBridge(search).declaration()).parameters).properties,
                    )["limit"]
                assertEquals(Int.MIN_VALUE.toDouble(), assertNotNull(limit).minimum)
                assertEquals(Int.MAX_VALUE.toDouble(), assertNotNull(limit).maximum)
            } finally {
                app.close()
            }
        }

    @Test
    fun `the app's own tools run through the ADK adapter, and a write stays a proposal`() =
        runTest {
            val app = appGraph()
            try {
                val tools: List<AppTool> = app.koin.get()
                val readOnly = tools.first { it.name == "get_task" }
                val proposal = tools.first { it.name == "create_task" }

                val port =
                    ScriptedCompletionPort(
                        listOf(
                            listOf(
                                ModelStreamFrame.ToolCallComplete(
                                    id = "call-1",
                                    name = "get_task",
                                    arguments = "{\"taskId\":\"no-such-task\"}",
                                ),
                            ),
                            listOf(
                                ModelStreamFrame.ToolCallComplete(
                                    id = "call-2",
                                    name = "create_task",
                                    arguments = "{\"title\":\"From the ADK spike\"}",
                                ),
                            ),
                            listOf(ModelStreamFrame.TextDelta("done")),
                        ),
                    )

                val events =
                    AdkTextGen({ spikeAgent(listOf(readOnly, proposal), port) })
                        .streamChat("go")
                        .toList()

                val calls = events.filterIsInstance<AgentEvent.ToolCallUpdated>()
                assertEquals(
                    listOf("get_task", "get_task", "create_task", "create_task"),
                    calls.map { it.name },
                )
                assertEquals(
                    listOf(
                        ToolCallStatus.RUNNING,
                        ToolCallStatus.COMPLETED,
                        ToolCallStatus.RUNNING,
                        ToolCallStatus.COMPLETED,
                    ),
                    calls.map { it.status },
                )

                // The write tool proposed; it did not write. The proposal is waiting, and no task
                // with that title exists — the app's own use case applies it, and only then.
                val proposals: ProposalRepository = app.koin.get()
                val waiting = proposals.watchWaitingProposals().first()
                assertTrue(
                    waiting.isNotEmpty(),
                    "the write tool did not leave a proposal waiting",
                )

                // The model was told what the tool did, in the tool's own words.
                val told =
                    port.requests
                        .last()
                        .messages
                        .filterIsInstance<ChatMessage.ToolResult>()
                        .last()
                assertTrue(
                    told.content.contains("proposalCreated"),
                    "the model was not told that a proposal was created: ${told.content}",
                )

                val tasks: TaskRepository = app.koin.get()
                val titles = tasks.observeAll().first().map { it.title }
                assertFalse(
                    titles.any { it.contains("From the ADK spike") },
                    "the proposal was applied by the spike; applying it belongs to the app's use case",
                )
            } finally {
                app.close()
            }
        }

    /** The application's own graph, with the test's platform module in it. */
    private fun appGraph(): KoinApplication =
        koinApplication {
            // KOIN-W003 is the same accepted tradeoff `ToolSurfaceWiringTest` takes:
            // the module set is composed at runtime, so the compile-time graph check
            // cannot see it.
            @Suppress("KoinCompilationForInternal")
            modules(
                listOf(coreLoggingModule()) +
                    domainModule() +
                    testPlatformModule(),
            )
        }
}
