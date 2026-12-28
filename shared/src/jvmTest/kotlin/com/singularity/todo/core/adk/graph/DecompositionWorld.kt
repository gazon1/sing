package com.singularity.todo.core.adk.graph

import com.singularity.todo.core.adk.AdkRunAssembly
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import com.singularity.todo.feature.ai.tools.FakeModelResolver
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlanner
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicInteger

/**
 * The world the decomposition runs in: the user's data, the ports behind it, and the operation.
 *
 * The graph's own tests and the tool's contract test both need the same world -- the user's
 * tasks, the proposals, and the use case that applies a proposal when the user confirms it --
 * and a fixture that is written twice is a fixture that drifts. So the world lives here, and
 * both lanes build it.
 */
internal class DecompositionWorld(
    /** The clock the world's timestamps come from. */
    val clock: FakeClock = FakeClock(),
    /** The user whose data the world holds. */
    val user: UserId = TestUsers.DEFAULT,
) {
    /** The proposals of the world. */
    val proposals = FakeProposalRepository(clock)

    /** The tasks of the world. */
    val tasks = FakeTaskRepository()

    /** The user the operation runs as. */
    val currentUser = FakeProfileAwareCurrentUser(user)

    private val tags = FakeTagsRepository()
    private val checklist = FakeChecklistRepository()
    private val timeTracking = FakeTimeTrackingRepository(clock)
    private val notes = FakeNotesRepository()
    private val projects = FakeProjectsRepository(FakeProfileAwareCurrentUser(user))
    private val deleteProject = DeleteProjectUseCase(projects, tasks)

    /**
     * The use case that applies a proposal's item when the user confirms it.
     *
     * The operation itself never calls it: it is here so that a test can ask what the user
     * gets after the proposal reaches them.
     */
    val apply =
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
                    checklist,
                    timeTracking,
                    notes,
                    projects,
                    deleteProject,
                    clock,
                    testReminderCleanup(),
                ),
        )

    /** The operation, with the ports it calls. */
    fun workflow(
        completion: CompletionPort = ScriptedCompletion(),
        policies: NodePolicies = NodePolicies.Default,
    ): AdkTaskDecompositionWorkflow =
        AdkTaskDecompositionWorkflow(
            completion = completion,
            models = FakeModelResolver(),
            proposals = proposals,
            currentUser = currentUser,
            clock = clock,
            runs = AdkRunAssembly(),
            policies = policies,
        )

    /** The request the operation is asked to answer. */
    fun request(): TaskDecompositionRequest = TaskDecompositionRequest(title = "Buy groceries")
}

/**
 * A completion port that answers, fails, or waits -- and counts the calls it got.
 *
 * The count is what the retry claims are made of: a test that says "the node was tried twice"
 * needs to count the tries, and the fake is the only place that can.
 */
internal class ScriptedCompletion(
    private val answer: String = PLAN,
    private val failure: Throwable? = null,
    private val failures: Int = 0,
    private val wait: Boolean = false,
) : CompletionPort {
    /** How many times the model was asked. */
    val calls = AtomicInteger()

    /** Completes when the model is asked the first time. */
    val started = CompletableDeferred<Unit>()

    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
    ): ChatMessage.Assistant {
        val attempt = calls.getAndIncrement()
        started.complete(Unit)
        if (attempt < failures) {
            failure?.let { throw it }
        }
        if (wait) {
            awaitCancellation()
        }
        return ChatMessage.Assistant(text = answer)
    }
}

/** The plan the fake model answers with -- two sub-tasks of one task. */
internal const val PLAN = """{"subTasks":["Buy milk","Buy bread"]}"""
