package com.singularity.todo.core.adk

import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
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
import org.koin.core.module.Module
import org.koin.dsl.module
import kotlin.time.Clock
import com.singularity.todo.feature.tags.Tag as AppTag

/** The plan the compound tool asks the model for. */
internal const val SUBTASKS = """{"subTasks":["Buy milk","Call the vet"]}"""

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
internal class AdkBoundaryWorld(val user: UserId = TestUsers.DEFAULT) {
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
     * The rows of the entity a tool can touch, whole.
     *
     * One entity at a time, and the rows as the domain holds them: the title, the
     * priority, the tags, the timestamps -- every field there is, without a snapshot
     * of its own.
     */
    suspend fun rows(entity: Entity): Map<String, Any> =
        when (entity) {
            Entity.TASKS -> {
                tasks.tasks.value.values
                    .associateBy { it.id.value }
            }

            Entity.NOTES -> {
                notes.notes.values.associateBy { it.id.value }
            }

            Entity.PROJECTS -> {
                projects.observeAll().first().associateBy { it.id.value }
            }

            Entity.TAGS -> {
                tags.observeAll().first().associateBy { it.id.value }
            }
        }

    /**
     * The user's data as a whole: every row of every entity, matched by id.
     *
     * The promise a proposal-gated tool makes is about all of the user's data, not
     * about the one kind of row the tool was asked to change: a tool that proposes a
     * task and writes a note has written. So the whole of it is what a test compares,
     * before and after the call -- the rows as the domain holds them, without a
     * serialization of their own.
     */
    suspend fun snapshot(): Map<Entity, Map<String, Any>> = Entity.entries.associateWith { rows(it) }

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

    /** The rows the tools act on. */
    fun seed() {
        tasks.seed(task)
        notes.seed(note)
        projects.seed(project)
        tags.seed(tag)
    }

    /** The one change a proposal holds. */
    suspend fun singleItem() =
        proposals
            .watchWaitingProposals()
            .first()
            .single()
            .items
            .single()
            .id
}

/**
 * The entities the tools write to.
 *
 * A tool proposes a change of one kind of row; these are the kinds of row there
 * are. A test that asks "did this tool write anything?" looks at all of them.
 */
internal enum class Entity {
    TASKS,
    NOTES,
    PROJECTS,
    TAGS,
}
