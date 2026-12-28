package com.singularity.todo.core.adk

import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The boundary between the in-app agent's tools and the user's data.
 *
 * ## The promise under test
 *
 * Every change to the user's data that the agent can reach is *proposed*, and a proposal
 * becomes a change only when the user says so. The agent itself never decides.
 *
 * ## Why the tools are called directly here
 *
 * The tools are the app's own: they are resolved from the app's own Koin graph, with only
 * the repositories, the clock, the identity and the model ports replaced by fakes. They are
 * called through the app's own `AppTool` contract, with the arguments as the JSON the model
 * sends -- the very call the agent's path ends in.
 *
 * The path from the model to the tool is ADK's, and it is proved where it belongs: the
 * runner-level smoke test (`AdkRuntimeSmokeTest`) proves that the arguments survive that
 * path and that the result comes back. What is proved here is the promise itself, and the
 * promise does not need a runtime to hold: a tool that writes instead of proposing writes
 * just as well without a runner around it, and a promise that needs a runner to notice a
 * violation is a promise that is checked only as often as the runner runs.
 *
 * ## Where the decisions live
 *
 * The decisions -- who may confirm what, and what happens when two taps race -- belong to
 * the use case that applies a proposal, and they are proved there
 * (`ApplyProposalItemUseCaseTest`), not here.
 */
@Tag("fast")
class AdkToolProposalBoundaryTest {
    // ─── The scenarios: every proposal-gated tool, driven on its own ──────────────

    /** One tool of the catalogue, and what it is expected to propose. */
    private class Scenario(
        val name: String,
        val args: (AdkBoundaryWorld) -> Map<String, Any?>,
        /** The kind of change the tool is expected to propose. */
        val kind: KClass<out ProposalItemKind>,
        /** How many changes the tool is expected to propose. */
        val items: Int = 1,
        /** A fragment the change the user reads has to carry. */
        val summary: String? = null,
    )

    /**
     * Every proposal-gated tool of the catalogue, with a call that makes it propose.
     *
     * The arguments are the ones a model would send: the tool reads them as JSON, so the
     * shape of the arguments is part of what is under test. The tool itself is not named
     * here -- it is resolved from the app's own graph, by the name the catalogue uses.
     */
    private fun scenarios(): List<Scenario> = taskScenarios() + projectScenarios() + noteScenarios() + tagScenarios()

    /** The tools that change tasks. */
    private fun taskScenarios(): List<Scenario> =
        listOf(
            Scenario(
                name = "create_task",
                args = { mapOf("title" to "Buy milk") },
                kind = ProposalItemKind.CreateTask::class,
                summary = "Buy milk",
            ),
            Scenario(
                name = "update_task",
                args = { mapOf("taskId" to it.task.id.value, "title" to "Renamed task") },
                kind = ProposalItemKind.SetTaskField::class,
                summary = "Renamed task",
            ),
            Scenario(
                name = "delete_task",
                args = { mapOf("taskId" to it.task.id.value) },
                kind = ProposalItemKind.DeleteTask::class,
            ),
            Scenario(
                name = "write_task_proposal",
                args = {
                    mapOf(
                        "taskId" to it.task.id.value,
                        "operation" to "set_title",
                        "value" to "Renamed task",
                    )
                },
                kind = ProposalItemKind.SetTaskField::class,
                summary = "Renamed task",
            ),
            Scenario(
                name = "decompose_and_create",
                args = { mapOf("title" to "Plan the week") },
                kind = ProposalItemKind.CreateTask::class,
                items = 2,
                summary = "Buy milk",
            ),
        )

    /** The tools that change projects. */
    private fun projectScenarios(): List<Scenario> =
        listOf(
            Scenario(
                name = "create_project",
                args = { mapOf("name" to "Kitchen") },
                kind = ProposalItemKind.CreateProject::class,
                summary = "Kitchen",
            ),
            Scenario(
                name = "update_project",
                args = { mapOf("projectId" to it.project.id.value, "name" to "Renamed project") },
                kind = ProposalItemKind.SetProjectField::class,
                summary = "Renamed project",
            ),
            Scenario(
                name = "delete_project",
                args = { mapOf("projectId" to it.project.id.value) },
                kind = ProposalItemKind.DeleteProject::class,
            ),
        )

    /** The tools that change notes. */
    private fun noteScenarios(): List<Scenario> =
        listOf(
            Scenario(
                name = "create_note",
                args = { mapOf("title" to "Agenda") },
                kind = ProposalItemKind.CreateNote::class,
                summary = "Agenda",
            ),
            Scenario(
                name = "update_note",
                args = { mapOf("noteId" to it.note.id.value, "title" to "Renamed note") },
                kind = ProposalItemKind.SetNoteFields::class,
                summary = "Renamed note",
            ),
            Scenario(
                name = "delete_note",
                args = { mapOf("noteId" to it.note.id.value) },
                kind = ProposalItemKind.DeleteNote::class,
            ),
        )

    /** The tools that change tags. */
    private fun tagScenarios(): List<Scenario> =
        listOf(
            Scenario(
                name = "create_tag",
                args = { mapOf("name" to "errand") },
                kind = ProposalItemKind.CreateTag::class,
                summary = "errand",
            ),
            Scenario(
                name = "delete_tag",
                args = { mapOf("tagId" to it.tag.id.value) },
                kind = ProposalItemKind.DeleteTag::class,
            ),
        )

    // ─── The promise ─────────────────────────────────────────────────────────────

    /**
     * Every proposal-gated tool of the catalogue is driven here.
     *
     * The scenarios name every tool the catalogue declares as proposal-gated, and this
     * test checks that the two agree. A fourteenth proposal-gated tool with no scenario
     * here would leave the promise unchecked, and every other test in this file would
     * still be green.
     */
    @Test
    fun `every proposal-gated tool of the catalogue is driven here`() {
        val gated =
            McpToolCatalog.catalog
                .filter { it.writeBehavior == WriteBehavior.PROPOSAL_WRITE }
                .map { it.name }
                .toSet()
        val driven = scenarios().map { it.name }.toSet()

        assertEquals(
            gated,
            driven,
            "the tools this test drives and the tools the catalogue calls proposal-gated " +
                "disagree. A proposal-gated tool with no scenario here would ship unchecked, " +
                "and every other test in this file would still be green.",
        )
    }

    /**
     * Every proposal-gated tool proposes the change it was asked for, and writes nothing.
     *
     * Three things have to be true at once, and each of them is a way the promise is
     * broken:
     *
     * - the tool proposes the change it was asked for -- a tool that proposes something
     *   else, or nothing, leaves the user to decide about a change they were never shown;
     * - the change waits for the user -- a tool that decides by itself has taken the
     *   decision away from the person whose data it is;
     * - the user's data is whole and unchanged -- a change nobody agreed to is a write,
     *   and the snapshot is what says that it did not happen.
     */
    @Test
    fun `every proposal-gated tool proposes its change and writes nothing`() =
        runTest {
            for (scenario in scenarios()) {
                val world = AdkBoundaryWorld()
                world.seed()
                withProductionToolbox(world) { toolbox ->
                    val tool = toolbox.tool(scenario.name)
                    val before = world.snapshot()
                    val beforeIds =
                        world.proposals
                            .watchWaitingProposals()
                            .first()
                            .map { it.id }
                            .toSet()

                    val answer = tool.execute(scenario.args(world).toJsonElement())

                    val fresh =
                        world.proposals
                            .watchWaitingProposals()
                            .first()
                            .filter { it.id !in beforeIds }
                    assertEquals(
                        1,
                        fresh.size,
                        "${scenario.name} proposed ${fresh.size} changes; the agent asks for one " +
                            "change at a time, and the user is shown what it proposed",
                    )
                    val proposal = fresh.single()
                    assertEquals(
                        scenario.items,
                        proposal.items.size,
                        "${scenario.name} proposed ${proposal.items.size} changes; the user is " +
                            "shown ${scenario.items}",
                    )
                    proposal.items.forEach { item ->
                        assertEquals(
                            ProposalItemStatus.Pending,
                            item.status,
                            "${scenario.name} decided a change itself. The decision is the user's.",
                        )
                    }
                    val kind = proposal.items.first().kind
                    assertEquals(
                        scenario.kind,
                        kind::class,
                        "${scenario.name} proposed a ${kind::class.simpleName}; the user is shown " +
                            "a ${scenario.kind.simpleName}",
                    )
                    scenario.summary?.let { fragment ->
                        assertTrue(
                            kind.humanSummary.contains(fragment),
                            "${scenario.name} proposed a change the user cannot read as theirs: " +
                                "\"${kind.humanSummary}\" does not carry \"$fragment\"",
                        )
                    }
                    assertTrue(
                        answer.contains(proposal.id.value),
                        "${scenario.name} did not tell the model which proposal it made: $answer",
                    )
                    assertEquals(
                        before,
                        world.snapshot(),
                        "${scenario.name} changed the user's data. A change nobody agreed to is " +
                            "not a proposal, it is a write.",
                    )
                }
            }
        }

    // ─── The snapshot itself ─────────────────────────────────────────────────────

    /**
     * The snapshot has to see more than the names.
     *
     * A snapshot of names only would stay green while a tool changed the priority of
     * a task, or its project, or its tags. Here the agent proposes a change of the
     * priority, the user confirms it, and the snapshot has to notice -- the title
     * stays the same the whole time.
     */
    @Test
    fun `the snapshot notices a change of a field that is not the title`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val before = world.snapshot()
                val tool = toolbox.tool("update_task")

                tool.execute(
                    mapOf("taskId" to world.task.id.value, "priority" to "high").toJsonElement(),
                )

                assertEquals(
                    before,
                    world.snapshot(),
                    "the tool changed the task before the user was asked",
                )

                val item = world.singleItem()
                val result = world.applier().confirm(item, world.user)
                assertTrue(result.isSuccess, "the confirmation failed: ${result.exceptionOrNull()?.message}")

                val after = world.snapshot()
                val id = world.task.id.value
                assertEquals(
                    rowField(before.tasks.getValue(id), "title"),
                    rowField(after.tasks.getValue(id), "title"),
                    "the title changed; this test is about another field",
                )
                assertNotEquals(
                    rowField(before.tasks.getValue(id), "priority"),
                    rowField(after.tasks.getValue(id), "priority"),
                    "the snapshot does not see the priority, so a change of it would pass unnoticed",
                )
            }
        }

    // ─── The decision, and only the user's ───────────────────────────────────────

    /**
     * The user's confirmation applies the change the agent proposed.
     *
     * The round trip, end to end and without a runtime: the tool proposes, the user
     * confirms, and the row the user was shown is the row that appears.
     */
    @Test
    fun `the user's confirmation applies the change the agent proposed`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                tool.execute(mapOf("title" to "Buy milk").toJsonElement())
                val item = world.singleItem()

                val result = world.applier().confirm(item, world.user)

                assertTrue(result.isSuccess, "the confirmation failed: ${result.exceptionOrNull()?.message}")
                assertEquals(
                    listOf("Buy milk", "Existing task"),
                    world.taskTitles(),
                    "the task the agent proposed was not created when the user said yes",
                )
            }
        }

    @Test
    fun `the user's refusal leaves the data unchanged`() =
        runTest {
            val world = AdkBoundaryWorld()
            world.seed()
            withProductionToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                tool.execute(mapOf("title" to "Buy milk").toJsonElement())
                val item = world.singleItem()
                val before = world.snapshot()

                val result = world.applier().reject(item, world.user, reason = "not now")

                assertTrue(result.isSuccess, "the refusal failed: ${result.exceptionOrNull()?.message}")
                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task exists although the user refused it",
                )
                assertEquals(
                    before,
                    world.snapshot(),
                    "the refusal changed the user's data",
                )
                assertEquals(
                    ProposalItemStatus.Rejected,
                    world.proposals.getItem(item)?.status,
                    "the change was not refused; it waits for a decision that was already made",
                )
            }
        }
}
