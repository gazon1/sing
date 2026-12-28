package com.singularity.todo.feature.ai

import com.singularity.todo.core.adk.graph.DecompositionWorld
import com.singularity.todo.core.adk.graph.ScriptedCompletion
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.feature.ai.tools.DecomposeAndCreateInput
import com.singularity.todo.feature.ai.tools.DecomposeAndCreateOutput
import com.singularity.todo.feature.ai.tools.DecomposeAndCreateTool
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The contract of the tool that breaks a task up.
 *
 * ## What is under test
 *
 * The tool is the edge the model reaches: it asks the operation to run and reports what it
 * produced. These tests drive the tool itself -- through the real operation, with the real
 * ports behind it -- and assert on what the user's data holds afterwards:
 *
 * - the plan is proposed and nothing is created;
 * - confirming the proposal creates the planned tasks, and turning it down creates nothing;
 * - a model that cannot be reached is answered with an empty plan, and nothing is proposed.
 *
 * ## Why this lane is the JVM's
 *
 * The operation the tool asks is a graph of typed nodes behind the agent runtime, and the
 * runtime is not on the common lane. The contract therefore lives where the operation lives,
 * and the gate that asks which proposal-gated tools have a contract test looks in both lanes
 * (`WriteToolsOnlyProposeTest`).
 */
@Tag("fast")
class DecomposeAndCreateToolContractTest {
    private val world = DecompositionWorld()

    @Test
    fun `the tool proposes the plan and creates nothing`() =
        runTest {
            val output = execute()

            assertTrue(output.proposalCreated, "the tool reported a proposal: ${output.error}")
            assertTrue(output.proposalId.isNotBlank(), "the proposal is named, so the user can find it")
            assertEquals("llm", output.planSource, "the plan came from the model")
            assertEquals(2, output.proposedTaskCount, "the plan holds two sub-tasks")
            assertTrue(
                world.tasks.tasks.value
                    .isEmpty(),
                "nothing was created: ${world.tasks.tasks.value.keys}",
            )

            val stored = world.proposals.watchProposal(ProposalId(output.proposalId)).first()
            assertNotNull(stored, "the proposal is in the store")
            assertEquals(2, stored.items.size, "one change per sub-task")
        }

    @Test
    fun `confirming the proposal creates the planned tasks`() =
        runTest {
            val output = execute()

            itemIds(output.proposalId).forEach { itemId ->
                val result = world.apply.confirm(itemId, world.user)
                assertTrue(result.isSuccess, "the confirmation succeeded: ${result.exceptionOrNull()?.message}")
            }

            val titles =
                world.tasks.tasks.value.values
                    .map { it.title }
                    .sorted()
            assertEquals(listOf("Buy bread", "Buy milk"), titles, "the planned tasks are in the user's list")
        }

    @Test
    fun `declining the proposal creates nothing`() =
        runTest {
            val output = execute()

            val ids = itemIds(output.proposalId)
            ids.forEach { itemId ->
                val result = world.apply.reject(itemId, world.user, reason = "too many tasks")
                assertTrue(result.isSuccess, "the refusal succeeded: ${result.exceptionOrNull()?.message}")
            }

            assertTrue(
                world.tasks.tasks.value
                    .isEmpty(),
                "nothing was created: ${world.tasks.tasks.value.keys}",
            )
        }

    @Test
    fun `a model that cannot be reached is answered with an empty plan`() =
        runTest {
            val completion =
                ScriptedCompletion(
                    failure = LlmFailure(LlmFailure.Kind.UNAUTHORIZED, message = "no api key"),
                    failures = Int.MAX_VALUE,
                )

            val output = execute(completion)

            assertFalse(output.proposalCreated, "no proposal was made: ${output.error}")
            assertEquals("empty", output.planSource, "the tool says where the plan did not come from")
            assertEquals(0, output.proposedTaskCount, "there is no plan, so there is nothing to propose")
            assertTrue(
                world.tasks.tasks.value
                    .isEmpty(),
                "nothing was created: ${world.tasks.tasks.value.keys}",
            )
        }

    // ─── Fixtures ────────────────────────────────────────────────────────────────

    /** The tool, driven by the operation the tool asks. */
    private suspend fun execute(completion: ScriptedCompletion = ScriptedCompletion()): DecomposeAndCreateOutput =
        Json.decodeFromString(
            DecomposeAndCreateOutput.serializer(),
            DecomposeAndCreateTool(world.workflow(completion)).execute(
                DecomposeAndCreateInput(title = "Buy groceries"),
            ),
        )

    private suspend fun itemIds(proposalId: String): List<ProposalItemId> =
        requireNotNull(
            world.proposals
                .watchProposal(ProposalId(proposalId))
                .first()
                ?.items,
        ).map { it.id }
}
