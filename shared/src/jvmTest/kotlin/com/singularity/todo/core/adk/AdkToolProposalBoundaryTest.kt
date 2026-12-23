package com.singularity.todo.core.adk

import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.ai.tools.CreateNoteTool
import com.singularity.todo.feature.ai.tools.CreateProjectTool
import com.singularity.todo.feature.ai.tools.CreateTagTool
import com.singularity.todo.feature.ai.tools.CreateTaskTool
import com.singularity.todo.feature.ai.tools.DecomposeAndCreateTool
import com.singularity.todo.feature.ai.tools.DeleteNoteTool
import com.singularity.todo.feature.ai.tools.DeleteProjectTool
import com.singularity.todo.feature.ai.tools.DeleteTagTool
import com.singularity.todo.feature.ai.tools.DeleteTaskTool
import com.singularity.todo.feature.ai.tools.UpdateNoteTool
import com.singularity.todo.feature.ai.tools.UpdateProjectTool
import com.singularity.todo.feature.ai.tools.UpdateTaskTool
import com.singularity.todo.feature.ai.tools.WriteTaskProposalTool
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlanner
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.singularity.todo.feature.tags.Tag as AppTag

/**
 * The boundary between the in-app ADK agent and the user's data.
 *
 * ## The promise under test
 *
 * Every change to the user's data that the in-app agent can reach is *proposed*, and a
 * proposal becomes a change only when the user says so. The agent itself never decides.
 *
 * ## How the agent is driven
 *
 * The tools are not called directly. A scripted ADK model asks for a tool call, ADK's own
 * runner dispatches it through the app's [AdkToolSet], and the app's own [AdkToolBridge]
 * hands it to the app's own tool. Everything between the model and the tool is the real
 * path: the toolset the agent is given, the kill switches it honours, and the bridge that
 * turns a model's arguments into the JSON the tools read.
 *
 * ## Why the whole set is driven
 *
 * The scenarios below name every tool the catalogue declares as proposal-gated, and a test
 * checks that the two agree. A fourteenth proposal-gated tool with no scenario here would
 * leave the promise unchecked, and every other test in this file would still be green.
 */
@Tag("fast")
class AdkToolProposalBoundaryTest {
    // ─── The world the tools act on ───────────────────────────────────────────────

    /**
     * The user's data, as the fakes hold it.
     *
     * A fresh world per scenario: the proposals of one tool must not be mistaken for the
     * proposals of another.
     */
    private class World {
        val clock = FakeClock()
        val user: UserId = TestUsers.DEFAULT
        val currentUser = FakeProfileAwareCurrentUser(user)
        val proposals = FakeProposalRepository(clock)
        val tasks = FakeTaskRepository(explicitCurrentUser = currentUser)
        val notes = FakeNotesRepository(currentUser = currentUser)
        val projects = FakeProjectsRepository(currentUser = currentUser)
        val tags = FakeTagsRepository(currentUser = currentUser)

        val task =
            Task(
                id = TaskId.generate(),
                title = "Existing task",
                priority = TaskPriority.Medium,
                kind = TaskKind.Task,
                tags = emptyList(),
                createdAt = clock.now(),
                updatedAt = clock.now(),
                userId = user,
            )
        val note =
            Note(
                id = NoteId.generate(),
                userId = user,
                title = "Existing note",
                createdAt = clock.now(),
                updatedAt = clock.now(),
            )
        val project =
            Project(
                id = ProjectId.generate(),
                name = "Existing project",
                color = 0,
                createdAt = clock.now(),
                updatedAt = clock.now(),
                userId = user,
            )
        val tag =
            AppTag(
                id = TagId.generate(),
                name = "chore",
                color = 0,
                createdAt = clock.now(),
                updatedAt = clock.now(),
                userId = user,
            )

        /**
         * The state of the user's own data, as a snapshot to compare.
         *
         * The snapshot holds every row the user owns and every field of it, so a
         * change of anything — not only of a name — shows up as a difference.
         */
        suspend fun snapshot(): UserDataSnapshot =
            UserDataSnapshot.of(
                tasks = tasks,
                notes = notes,
                projects = projects,
                tags = tags,
            )

        /** The titles of the tasks the user has. */
        fun taskTitles(): List<String> =
            tasks.tasks.value.values
                .map { it.title }
                .sorted()

        /** The applier the user reaches for when they decide about a proposal. */
        fun applier(): ApplyProposalItemUseCase =
            ApplyProposalItemUseCase(
                proposals = proposals,
                tasks = tasks,
                notes = notes,
                projects = projects,
                tags = tags,
                planner = ProposalPlanner(clock),
                dispatch =
                    ProposalDispatch(
                        tasks,
                        tags,
                        FakeChecklistRepository(),
                        FakeTimeTrackingRepository(clock),
                        notes,
                        projects,
                        DeleteProjectUseCase(projects, tasks),
                        clock,
                        testReminderCleanup(),
                    ),
            )
    }

    // ─── The scenarios: every proposal-gated tool, driven through ADK ────────────

    /** One tool, the arguments the model sends for it, and the world it acts on. */
    private class Scenario(val world: World, val tool: AppTool, val args: Map<String, Any?>)

    /**
     * Every proposal-gated tool of the catalogue, with a call that makes it propose.
     *
     * The arguments are the ones a model would send: the tool reads them as JSON, so the
     * shape of the arguments is part of what is under test.
     */
    private fun scenarios(): List<Scenario> =
        listOf(
            scenario({ CreateTaskTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("title" to "Buy milk")
            },
            scenario({ UpdateTaskTool(it.proposals, it.tasks, it.currentUser, it.clock) }) {
                mapOf("taskId" to it.task.id.value, "title" to "Renamed task")
            },
            scenario({ DeleteTaskTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("taskId" to it.task.id.value)
            },
            scenario({ WriteTaskProposalTool(it.proposals, it.tasks, it.currentUser, it.clock) }) {
                mapOf("taskId" to it.task.id.value, "operation" to "set_title", "value" to "Renamed task")
            },
            scenario({
                DecomposeAndCreateTool(
                    it.proposals,
                    it.clock,
                    ScriptedCompletionPort(),
                    ScriptedModelResolver(),
                    it.currentUser,
                )
            }) {
                mapOf("title" to "Plan the week")
            },
            scenario({ CreateProjectTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("name" to "Kitchen")
            },
            scenario({ UpdateProjectTool(it.proposals, it.projects, it.currentUser, it.clock) }) {
                mapOf("projectId" to it.project.id.value, "name" to "Renamed project")
            },
            scenario({ DeleteProjectTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("projectId" to it.project.id.value)
            },
            scenario({ CreateNoteTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("title" to "Agenda")
            },
            scenario({ UpdateNoteTool(it.proposals, it.notes, it.currentUser, it.clock) }) {
                mapOf("noteId" to it.note.id.value, "title" to "Renamed note")
            },
            scenario({ DeleteNoteTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("noteId" to it.note.id.value)
            },
            scenario({ CreateTagTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("name" to "errand")
            },
            scenario({ DeleteTagTool(it.proposals, it.currentUser, it.clock) }) {
                mapOf("tagId" to it.tag.id.value)
            },
        )

    /** A scenario in a world of its own, with the rows the tool acts on. */
    private fun scenario(
        build: (World) -> AppTool,
        args: (World) -> Map<String, Any?>,
    ): Scenario {
        val world = World()
        world.tasks.seed(world.task)
        world.notes.seed(world.note)
        world.projects.seed(world.project)
        world.tags.seed(world.tag)
        return Scenario(world = world, tool = build(world), args = args(world))
    }

    // ─── The promise ─────────────────────────────────────────────────────────────

    @Test
    fun `every proposal-gated tool of the catalogue is driven here`() {
        val gated =
            McpToolCatalog.catalog
                .filter { it.writeBehavior == WriteBehavior.PROPOSAL_WRITE }
                .map { it.name }
                .toSet()
        val driven = scenarios().map { it.tool.name }.toSet()

        assertEquals(
            gated,
            driven,
            "the tools this test drives and the tools the catalogue calls proposal-gated " +
                "disagree. A proposal-gated tool with no scenario here would ship unchecked, " +
                "and every other test in this file would still be green.",
        )
    }

    @Test
    fun `every proposal-gated tool, driven through the agent, proposes the change and writes nothing`() =
        runTest {
            for (scenario in scenarios()) {
                val before = scenario.world.snapshot()

                val run = runAdkToolCall(scenario.tool, scenario.args)

                assertTrue(
                    run.events.any { event -> event.calledTool(scenario.tool.name) },
                    "${scenario.tool.name} was never called; the run did not reach the tool",
                )
                assertNull(
                    run.failure,
                    "the run of ${scenario.tool.name} failed: ${run.failure?.message}",
                )
                val answer =
                    assertNotNull(
                        run.events.answerFor(scenario.tool.name),
                        "${scenario.tool.name} was never answered; the tool did not finish",
                    )
                assertTrue(
                    answer.carriesResult(),
                    "${scenario.tool.name} did not answer with its result: ${answer.response}",
                )
                assertEquals(
                    before,
                    scenario.world.snapshot(),
                    "${scenario.tool.name} changed the user's data. A change nobody agreed to is " +
                        "not a proposal, it is a write.",
                )
                val proposals =
                    scenario.world.proposals
                        .watchWaitingProposals()
                        .first()
                assertTrue(
                    proposals.isNotEmpty(),
                    "${scenario.tool.name} changed nothing and proposed nothing; the user is " +
                        "never told about the change the agent wanted to make",
                )
                assertTrue(
                    proposals.flatMap { it.items }.all { it.status == ProposalItemStatus.Pending },
                    "${scenario.tool.name} decided a change itself. The decision is the user's.",
                )
            }
        }

    // ─── The snapshot itself ─────────────────────────────────────────────────────

    /**
     * The snapshot has to see more than the names.
     *
     * A snapshot of names only would stay green while a tool changed the priority of
     * a task, or its project, or its tags. Here the agent proposes a change of the
     * priority, the user confirms it, and the snapshot has to notice — the title
     * stays the same the whole time.
     */
    @Test
    fun `the snapshot notices a change of a field that is not the title`() =
        runTest {
            val world = World()
            world.tasks.seed(world.task)
            val before = world.snapshot()
            val tool = UpdateTaskTool(world.proposals, world.tasks, world.currentUser, world.clock)

            val run =
                runAdkToolCall(
                    tool,
                    mapOf("taskId" to world.task.id.value, "priority" to "high"),
                )

            assertNull(run.failure, "the run of update_task failed: ${run.failure?.message}")
            assertEquals(
                before,
                world.snapshot(),
                "the tool changed the task before the user was asked",
            )

            val item = singleItem(world)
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

    // ─── The decision, and only the user's ───────────────────────────────────────

    @Test
    fun `the user's confirmation applies the change the agent proposed`() =
        runTest {
            val scenario = scenarioFor("create_task")
            runAdkToolCall(scenario.tool, scenario.args)
            val item = singleItem(scenario.world)

            val result = scenario.world.applier().confirm(item, scenario.world.user)

            assertTrue(result.isSuccess, "the confirmation failed: ${result.exceptionOrNull()?.message}")
            assertEquals(
                listOf("Buy milk", "Existing task"),
                scenario.world.taskTitles(),
                "the task the agent proposed was not created when the user said yes",
            )
        }

    @Test
    fun `a second confirmation applies nothing more`() =
        runTest {
            val scenario = scenarioFor("create_task")
            runAdkToolCall(scenario.tool, scenario.args)
            val item = singleItem(scenario.world)
            val applier = scenario.world.applier()

            applier.confirm(item, scenario.world.user)
            val second = applier.confirm(item, scenario.world.user)

            assertTrue(second.isFailure, "the second confirmation reported success; a change can be decided once")
            assertEquals(
                1,
                scenario.world.taskTitles().count { it == "Buy milk" },
                "the task was created twice. A second tap is not a second change.",
            )
        }

    @Test
    fun `the user's refusal leaves the data unchanged`() =
        runTest {
            val scenario = scenarioFor("create_task")
            runAdkToolCall(scenario.tool, scenario.args)
            val item = singleItem(scenario.world)

            val result = scenario.world.applier().reject(item, scenario.world.user, reason = "not now")

            assertTrue(result.isSuccess, "the refusal failed: ${result.exceptionOrNull()?.message}")
            assertEquals(
                listOf("Existing task"),
                scenario.world.taskTitles(),
                "the task exists although the user refused it",
            )
            assertEquals(
                ProposalItemStatus.Rejected,
                scenario.world.proposals
                    .getItem(item)
                    ?.status,
                "the change was not refused; it waits for a decision that was already made",
            )
        }

    @Test
    fun `a confirmation that belongs to another user applies nothing`() =
        runTest {
            val scenario = scenarioFor("create_task")
            runAdkToolCall(scenario.tool, scenario.args)
            val item = singleItem(scenario.world)

            scenario.world.applier().confirm(item, UserId("somebody-else"))

            assertEquals(
                listOf("Existing task"),
                scenario.world.taskTitles(),
                "the task was created by a confirmation meant for another user",
            )
            assertEquals(
                ProposalItemStatus.Pending,
                scenario.world.proposals
                    .getItem(item)
                    ?.status,
                "the change was decided without the user who owns it",
            )
        }

    @Test
    fun `a confirmation of a withdrawn change applies nothing`() =
        runTest {
            val scenario = scenarioFor("create_task")
            runAdkToolCall(scenario.tool, scenario.args)
            val item = singleItem(scenario.world)
            val proposal =
                scenario.world.proposals
                    .watchWaitingProposals()
                    .first()
                    .single()
            scenario.world.proposals.retract(proposal.id, scenario.world.user)

            val result = scenario.world.applier().confirm(item, scenario.world.user)

            assertTrue(result.isFailure, "a withdrawn change was confirmed")
            assertEquals(
                listOf("Existing task"),
                scenario.world.taskTitles(),
                "the task was created although the change had been withdrawn",
            )
        }

    // ─── The kill switches ───────────────────────────────────────────────────────

    @Test
    fun `a tool whose switch is off is not even declared to the model`() =
        runTest {
            val world = World()
            val tool = CreateTaskTool(world.proposals, world.currentUser, world.clock)

            val run = runAdkToolCall(tool, mapOf("title" to "Buy milk"), flags = mapOf(tool.name to false))

            assertNull(run.failure, "the run failed: ${run.failure?.message}")
            assertFalse(
                run.model.sawTools.contains(tool.name),
                "the model was shown ${tool.name}, whose switch is off. A tool that is switched " +
                    "off is not offered at all.",
            )
            assertFalse(
                run.toolsetNames.contains(tool.name),
                "the toolset still carries ${tool.name}; the switch is read when the tools are asked for",
            )
        }

    @Test
    fun `a model that calls a switched-off tool anyway reaches nothing`() =
        runTest {
            val world = World()
            val tool = CreateTaskTool(world.proposals, world.currentUser, world.clock)
            val before = world.snapshot()

            val run = runAdkToolCall(tool, mapOf("title" to "Buy milk"), flags = mapOf(tool.name to false))

            assertNull(run.failure, "the run failed: ${run.failure?.message}")
            assertEquals(
                before,
                world.snapshot(),
                "the switched-off tool wrote the user's data",
            )
            assertTrue(
                world.proposals
                    .watchWaitingProposals()
                    .first()
                    .isEmpty(),
                "the switched-off tool proposed a change",
            )
            // The tool is not in the agent's catalogue at all, so ADK cannot run it: the
            // call is answered with an error instead of a result. The switch is not a
            // request the tool may refuse -- the tool is simply not there.
            val answer = run.events.answerFor(tool.name)
            assertNotNull(answer, "the run did not answer the call to ${tool.name} at all")
            assertTrue(
                answer.response.containsKey("error"),
                "the call to ${tool.name} was answered with a result: the tool ran although it " +
                    "is switched off",
            )
            assertFalse(
                answer.response.containsKey("result"),
                "the switched-off tool answered with its result",
            )
        }

    // ─── The helpers ─────────────────────────────────────────────────────────────

    /** The scenario of one tool, by name. */
    private fun scenarioFor(name: String): Scenario = scenarios().single { it.tool.name == name }

    /** The one change a proposal holds. */
    private suspend fun singleItem(world: World) =
        world.proposals
            .watchWaitingProposals()
            .first()
            .single()
            .items
            .single()
            .id

    /** The model the compound tool asks for a plan. */
    private class ScriptedCompletionPort : CompletionPort {
        override suspend fun complete(
            messages: List<ChatMessage>,
            model: ModelId,
        ): ChatMessage.Assistant =
            ChatMessage.Assistant(
                text = """{"subTasks":["Buy milk","Call the vet"]}""",
            )
    }

    /** The model the compound tool resolves. */
    private class ScriptedModelResolver : ModelResolver {
        override suspend fun resolve(): ModelId = ModelId(provider = "scripted", model = "scripted")
    }
}
