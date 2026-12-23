package com.singularity.todo.core.adk

import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.McpToolCatalog
import com.singularity.todo.feature.ai.WriteBehavior
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.profile.scopedUserIdFor
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.proposals.domain.model.DecidedActor
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlanner
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tags.TagsRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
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
import org.koin.core.module.Module
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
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
 * ## Where the tools come from
 *
 * The tools are the app's own: they are resolved from the app's own Koin graph, with only
 * the repositories, the clock, the current user and the model ports replaced by fakes. A
 * test that built its own tool would prove that *a* tool of that name behaves well -- not
 * that the tool the app hands to the agent does. The wiring and the behaviour are the same
 * thing here, so a re-wiring that swapped an implementation would take these tests with it.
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
     *
     * @param user the identity that owns the rows -- and, in production, the profile-
     *   scoped identity: the profile is the prefix of the id, so a change of profile is a
     *   change of owner as far as the proposals are concerned.
     */
    private class World(val user: UserId = TestUsers.DEFAULT) {
        val clock = FakeClock()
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
         * The bindings the app's own graph is given instead of its own.
         *
         * Only what the tools touch: the repositories they read and write, the clock, the
         * identity they stamp their changes with, and the two ports the model tools ask for
         * a plan. Everything else -- the tool list, the tool factories -- is production.
         */
        fun overrides(): Module =
            module {
                single<ProposalRepository> { proposals }
                single<TaskRepository> { tasks }
                single<NotesRepository> { notes }
                single<ProjectsRepository> { projects }
                single<TagsRepository> { tags }
                single<ProfileAwareCurrentUser> { currentUser }
                single<Clock> { clock }
                single<CompletionPort> { ScriptedCompletionPort(SUBTASKS) }
                single<ModelResolver> { ScriptedModelResolver() }
            }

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

    /** One tool of the catalogue, and the arguments the model sends for it. */
    private class Scenario(val name: String, val args: (World) -> Map<String, Any?>)

    /**
     * Every proposal-gated tool of the catalogue, with a call that makes it propose.
     *
     * The arguments are the ones a model would send: the tool reads them as JSON, so the
     * shape of the arguments is part of what is under test. The tool itself is not named
     * here -- it is resolved from the app's own graph, by the name the catalogue uses.
     */
    private fun scenarios(): List<Scenario> =
        listOf(
            Scenario("create_task") {
                mapOf("title" to "Buy milk")
            },
            Scenario("update_task") {
                mapOf("taskId" to it.task.id.value, "title" to "Renamed task")
            },
            Scenario("delete_task") {
                mapOf("taskId" to it.task.id.value)
            },
            Scenario("write_task_proposal") {
                mapOf("taskId" to it.task.id.value, "operation" to "set_title", "value" to "Renamed task")
            },
            Scenario("decompose_and_create") {
                mapOf("title" to "Plan the week")
            },
            Scenario("create_project") {
                mapOf("name" to "Kitchen")
            },
            Scenario("update_project") {
                mapOf("projectId" to it.project.id.value, "name" to "Renamed project")
            },
            Scenario("delete_project") {
                mapOf("projectId" to it.project.id.value)
            },
            Scenario("create_note") {
                mapOf("title" to "Agenda")
            },
            Scenario("update_note") {
                mapOf("noteId" to it.note.id.value, "title" to "Renamed note")
            },
            Scenario("delete_note") {
                mapOf("noteId" to it.note.id.value)
            },
            Scenario("create_tag") {
                mapOf("name" to "errand")
            },
            Scenario("delete_tag") {
                mapOf("tagId" to it.tag.id.value)
            },
        )

    // ─── The promise ─────────────────────────────────────────────────────────────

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
     * The tools under test are the tools the app hands to the agent.
     *
     * A test that built its own tool would prove that *a* tool of that name behaves well.
     * The scenarios drive the instances the app's own graph resolves, and this test says
     * so: the instance is the wired one, and the wired one is the class the catalogue
     * declares. A re-wiring that answered a name with another implementation would fail
     * here instead of quietly passing every behavioural test below.
     */
    @Test
    fun `the tools under test are the ones the app wires`() =
        runTest {
            val world = World()
            withToolbox(world) { toolbox ->
                for (scenario in scenarios()) {
                    val tool = toolbox.tool(scenario.name)
                    val entry =
                        assertNotNull(
                            McpToolCatalog.byName(scenario.name),
                            "${scenario.name} is wired but the catalogue does not declare it",
                        )
                    assertEquals(
                        entry.toolClass,
                        tool::class,
                        "the app wires a different implementation of ${scenario.name} than the " +
                            "catalogue declares. The behaviour below is proved for the tool the " +
                            "app hands to the agent, so the wiring and the promise have to agree.",
                    )
                    assertSame(
                        toolbox.tool(scenario.name),
                        tool,
                        "the tool under test is not the instance the app's graph hands out",
                    )
                }
            }
        }

    @Test
    fun `every proposal-gated tool, driven through the agent, proposes the change and writes nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                for (scenario in scenarios()) {
                    val tool = toolbox.tool(scenario.name)
                    val before = world.snapshot()
                    val proposedBefore =
                        world.proposals
                            .watchWaitingProposals()
                            .first()
                            .size

                    val run = runAdkToolCall(tool, scenario.args(world), id = "call-${scenario.name}")

                    assertTrue(
                        run.events.any { event -> event.calledTool(tool.name) },
                        "${tool.name} was never called; the run did not reach the tool",
                    )
                    assertNull(
                        run.failure,
                        "the run of ${tool.name} failed: ${run.failure?.message}",
                    )
                    val answer =
                        assertNotNull(
                            run.events.answerFor(tool.name),
                            "${tool.name} was never answered; the tool did not finish",
                        )
                    assertTrue(
                        answer.carriesResult(),
                        "${tool.name} did not answer with its result: ${answer.response}",
                    )
                    assertEquals(
                        before,
                        world.snapshot(),
                        "${tool.name} changed the user's data. A change nobody agreed to is " +
                            "not a proposal, it is a write.",
                    )
                    val proposals = world.proposals.watchWaitingProposals().first()
                    assertTrue(
                        proposals.size > proposedBefore,
                        "${tool.name} changed nothing and proposed nothing; the user is " +
                            "never told about the change the agent wanted to make",
                    )
                    assertTrue(
                        proposals.flatMap { it.items }.all { it.status == ProposalItemStatus.Pending },
                        "${tool.name} decided a change itself. The decision is the user's.",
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
     * priority, the user confirms it, and the snapshot has to notice — the title
     * stays the same the whole time.
     */
    @Test
    fun `the snapshot notices a change of a field that is not the title`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val before = world.snapshot()
                val tool = toolbox.tool("update_task")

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
        }

    // ─── The decision, and only the user's ───────────────────────────────────────

    @Test
    fun `the user's confirmation applies the change the agent proposed`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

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
    fun `a second confirmation applies nothing more`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)
                val applier = world.applier()

                applier.confirm(item, world.user)
                val second = applier.confirm(item, world.user)

                assertTrue(second.isFailure, "the second confirmation reported success; a change can be decided once")
                assertEquals(
                    1,
                    world.taskTitles().count { it == "Buy milk" },
                    "the task was created twice. A second tap is not a second change.",
                )
            }
        }

    @Test
    fun `the user's refusal leaves the data unchanged`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

                val result = world.applier().reject(item, world.user, reason = "not now")

                assertTrue(result.isSuccess, "the refusal failed: ${result.exceptionOrNull()?.message}")
                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task exists although the user refused it",
                )
                assertEquals(
                    ProposalItemStatus.Rejected,
                    world.proposals.getItem(item)?.status,
                    "the change was not refused; it waits for a decision that was already made",
                )
            }
        }

    @Test
    fun `a confirmation that belongs to another user applies nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

                world.applier().confirm(item, UserId("somebody-else"))

                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task was created by a confirmation meant for another user",
                )
                assertEquals(
                    ProposalItemStatus.Pending,
                    world.proposals.getItem(item)?.status,
                    "the change was decided without the user who owns it",
                )
            }
        }

    @Test
    fun `a confirmation of a withdrawn change applies nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)
                val proposal =
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .single()
                world.proposals.retract(proposal.id, world.user)

                val result = world.applier().confirm(item, world.user)

                assertTrue(result.isFailure, "a withdrawn change was confirmed")
                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task was created although the change had been withdrawn",
                )
            }
        }

    // ─── A confirmation that does not match ──────────────────────────────────────

    /**
     * A confirmation of one change does not apply another one.
     *
     * The agent proposes, and it may propose twice. The user confirms one of the two
     * changes: the other one is still theirs to decide, and it stays untouched.
     */
    @Test
    fun `a confirmation applies the change it names and no other`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "First"), id = "call-1")
                val first =
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .single()
                runAdkToolCall(tool, mapOf("title" to "Second"), id = "call-2")
                val second =
                    world.proposals
                        .watchWaitingProposals()
                        .first()
                        .single { it.id != first.id }
                val firstItem = first.items.single().id
                val secondItem = second.items.single().id

                val result = world.applier().confirm(secondItem, world.user)

                assertTrue(result.isSuccess, "the confirmation failed: ${result.exceptionOrNull()?.message}")
                assertEquals(
                    listOf("Existing task", "Second"),
                    world.taskTitles(),
                    "the change that was not confirmed was applied as well",
                )
                assertEquals(
                    ProposalItemStatus.Pending,
                    world.proposals.getItem(firstItem)?.status,
                    "the other change was decided by a confirmation meant for another one",
                )
            }
        }

    /**
     * A confirmation of a change that is not there applies nothing.
     *
     * The id of a change is what the user taps on. An id that names no change -- a stale
     * one, a mistyped one, one from another device -- must not apply anything, and must not
     * decide the change that *is* there.
     */
    @Test
    fun `a confirmation of a change that does not exist applies nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

                val result = world.applier().confirm(ProposalItemId.fromString("no-such-change"), world.user)

                assertTrue(result.isFailure, "a confirmation of a change that is not there reported success")
                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "a change was applied by a confirmation that named no change",
                )
                assertEquals(
                    ProposalItemStatus.Pending,
                    world.proposals.getItem(item)?.status,
                    "the change that is there was decided by a confirmation meant for another one",
                )

                val afterwards = world.applier().confirm(item, world.user)
                assertTrue(
                    afterwards.isSuccess,
                    "the change that is there could not be confirmed after a wrong confirmation: " +
                        "${afterwards.exceptionOrNull()?.message}",
                )
                assertEquals(
                    listOf("Buy milk", "Existing task"),
                    world.taskTitles(),
                    "the change that is there was not applied when it was confirmed",
                )
            }
        }

    /**
     * A confirmation from another profile applies nothing.
     *
     * A profile is a namespace: the rows of one profile are not the rows of another, and
     * the identity that owns a change carries the profile. A confirmation that carries
     * another profile's identity is a confirmation of another user's change -- so it must
     * apply nothing, and leave the change waiting for the user it belongs to.
     */
    @Test
    fun `a confirmation from another profile applies nothing`() =
        runTest {
            val mine = scopedUserIdFor(ProfileId.fromString("profile-a"), UserId("test-user"))
            val theirs = scopedUserIdFor(ProfileId.fromString("profile-b"), UserId("test-user"))
            val world = World(user = mine)
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

                world.applier().confirm(item, theirs)

                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task was created by a confirmation that carried another profile",
                )
                assertEquals(
                    ProposalItemStatus.Pending,
                    world.proposals.getItem(item)?.status,
                    "the change was decided by a confirmation that carried another profile",
                )

                val afterwards = world.applier().confirm(item, mine)
                assertTrue(
                    afterwards.isSuccess,
                    "the change could not be confirmed by the profile that owns it: " +
                        "${afterwards.exceptionOrNull()?.message}",
                )
                assertEquals(
                    listOf("Buy milk", "Existing task"),
                    world.taskTitles(),
                    "the change was not applied when its own profile confirmed it",
                )
            }
        }

    /**
     * A decision that lost the race applies nothing.
     *
     * Between the moment the user taps and the moment the change is claimed, another
     * decision can land. The claim is a compare-and-set: the loser of the race applies
     * nothing, and the change stays decided by the decision that won -- not by the tap
     * that lost.
     */
    @Test
    fun `a confirmation that lost the race applies nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                runAdkToolCall(tool, mapOf("title" to "Buy milk"), id = "call-1")
                val item = singleItem(world)

                // The other tap lands first: it decides the change while this one is on its
                // way. The claim of the confirmation that follows finds the row decided.
                var inside = false
                world.proposals.beforeClaim = {
                    if (!inside) {
                        inside = true
                        world.proposals.claim(
                            item,
                            ProposalItemStatus.Rejected,
                            ProposalItemStatus.Pending,
                            DecidedActor.User,
                            "decided elsewhere",
                            world.user,
                        )
                    }
                }

                world.applier().confirm(item, world.user)

                assertEquals(
                    listOf("Existing task"),
                    world.taskTitles(),
                    "the task was created although the change had already been decided",
                )
                assertEquals(
                    ProposalItemStatus.Rejected,
                    world.proposals.getItem(item)?.status,
                    "the confirmation overwrote the decision that won the race",
                )
            }
        }

    // ─── The kill switches ───────────────────────────────────────────────────────

    @Test
    fun `a tool whose switch is off is not even declared to the model`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")

                val run =
                    runAdkToolCall(
                        tool,
                        mapOf("title" to "Buy milk"),
                        flags = { mapOf(tool.name to false) },
                    )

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
        }

    @Test
    fun `a model that calls a switched-off tool anyway reaches nothing`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.snapshot()

                val run =
                    runAdkToolCall(
                        tool,
                        mapOf("title" to "Buy milk"),
                        flags = { mapOf(tool.name to false) },
                    )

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
        }

    /**
     * A switch that is turned off between two requests is read on the next request.
     *
     * The switches are not a snapshot taken when the agent starts: they are read every
     * time the tools are asked for. So a switch that is turned off while the agent is
     * talking takes the tool away from the next request -- and a model that calls it
     * anyway reaches nothing.
     */
    @Test
    fun `a switch turned off between two requests is read on the next one`() =
        runTest {
            val world = World()
            seed(world)
            withToolbox(world) { toolbox ->
                val tool = toolbox.tool("create_task")
                val before = world.snapshot()
                var enabled = true

                val run =
                    runAdkSession(
                        toolbox = listOf(tool),
                        script =
                            listOf(
                                toolCall("create_task", mapOf("title" to "First"), id = "call-1"),
                                toolCall("create_task", mapOf("title" to "Second"), id = "call-2"),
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
                    before,
                    world.snapshot(),
                    "the tool wrote the user's data although its switch was off",
                )
                val proposals = world.proposals.watchWaitingProposals().first()
                assertEquals(
                    1,
                    proposals.size,
                    "the tool proposed a change although its switch was off",
                )
                val answer = run.events.answerFor(tool.name, id = "call-2")
                assertNotNull(answer, "the run did not answer the call to ${tool.name} at all")
                assertTrue(
                    answer.response.containsKey("error"),
                    "the call to the switched-off tool was answered with a result: the tool ran " +
                        "although its switch was off",
                )
            }
        }

    // ─── The helpers ─────────────────────────────────────────────────────────────

    /** The app's own toolbox, built for this world, closed when the test is over. */
    private suspend fun withToolbox(
        world: World,
        block: suspend (ProductionToolbox) -> Unit,
    ) {
        productionToolbox(world.overrides()).use { toolbox -> block(toolbox) }
    }

    /** The rows the tools act on. */
    private fun seed(world: World) {
        world.tasks.seed(world.task)
        world.notes.seed(world.note)
        world.projects.seed(world.project)
        world.tags.seed(world.tag)
    }

    /** The one change a proposal holds. */
    private suspend fun singleItem(world: World) =
        world.proposals
            .watchWaitingProposals()
            .first()
            .single()
            .items
            .single()
            .id

    /** The model's answer: the work is done. */
    private fun doneAnswer(): LlmResponse = LlmResponse(content = Content.fromText(Role.MODEL, "Done."))

    private companion object {
        /** The plan the compound tool asks the model for. */
        const val SUBTASKS = """{"subTasks":["Buy milk","Call the vet"]}"""
    }
}
