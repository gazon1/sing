package com.singularity.todo.core.adk.graph

import com.google.adk.kt.events.Event
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.workflow.Node
import com.singularity.todo.core.adk.AdkRunAssembly
import com.singularity.todo.core.adk.AdkRunRequest
import com.singularity.todo.core.auth.CurrentUser
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import com.singularity.todo.feature.ai.tools.FakeModelResolver
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ApplyProposalItemUseCase
import com.singularity.todo.feature.proposals.domain.usecase.ProposalDispatch
import com.singularity.todo.feature.proposals.domain.usecase.ProposalPlanner
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import com.singularity.todo.test.fakes.FakeTagsRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTimeTrackingRepository
import com.singularity.todo.test.fakes.TestUsers
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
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
    val currentUser = SwitchableProfileAwareCurrentUser(user)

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
        runs: AdkRunAssembly = AdkRunAssembly(),
    ): AdkTaskDecompositionWorkflow =
        AdkTaskDecompositionWorkflow(
            completion = completion,
            models = FakeModelResolver(),
            proposals = proposals,
            currentUser = currentUser,
            clock = clock,
            runs = runs,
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
    /**
     * Holds the answer until the test lets it go.
     *
     * The seam for a run that is in flight while the world moves under it: the model is asked,
     * the test sees that it was asked, and the answer waits for the test to release it.
     */
    private val gate: CompletableDeferred<Unit>? = null,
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
        gate?.await()
        if (wait) {
            awaitCancellation()
        }
        return ChatMessage.Assistant(text = answer)
    }
}

/**
 * The current user whose scope can be moved while a run is in flight.
 *
 * The app's fake follows the auth session, so it cannot show a scope that changes under a
 * running operation -- and that is exactly what a run has to survive. This one names one scope
 * and can be moved to another, so a test can switch the profile while the model is answering.
 *
 * It is a test double and not a production seam: the production class stays as it is, and the
 * switch is the fake's own doing.
 */
internal class SwitchableProfileAwareCurrentUser(
    initialUserId: UserId = TestUsers.DEFAULT,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
) : ProfileAwareCurrentUser(
        currentUser = CurrentUser(FakeAuthRepository(Session.Anonymous(initialUserId)), scope),
        profileRepository = FakeProfileRepository(),
        scope = scope,
    ) {
    private val scoped = MutableStateFlow(initialUserId)

    override val scopedUserId: StateFlow<UserId> = scoped.asStateFlow()

    /** Moves the scope the current identity names -- the profile that was switched to. */
    fun switchScopeTo(userId: UserId) {
        scoped.value = userId
    }
}

/**
 * A run that fails with a fatal error before the graph starts.
 *
 * The runtime fails a node in its own ways, but it cannot be asked to fail the way the JVM
 * fails -- and the operation has to tell the two apart: a node that could not be reached is an
 * empty plan, a fatal error is not.
 */
internal class FatalRun(private val failure: Throwable) : AdkRunAssembly() {
    override fun runGraph(
        root: Node,
        request: AdkRunRequest,
        plugins: List<Plugin>,
    ): Flow<Event> = throw failure
}

/** The plan the fake model answers with -- two sub-tasks of one task. */
internal const val PLAN = """{"subTasks":["Buy milk","Buy bread"]}"""

/**
 * A run that fails as soon as the proposal is in the store.
 *
 * The failure is one a run can have after the proposal was created: the stream of the run's
 * events breaks, and the run ends before it has published its result. The proposal is in the
 * store, and the operation still has to answer with it.
 *
 * The break stands where the run's events are carried, because that is the one place where a
 * failure can be produced on demand -- the runtime itself fails a node in its own ways, and a
 * test cannot ask it to fail this one.
 */
internal class FailingAfterProposal(
    private val delegate: AdkRunAssembly,
    /** Whether the proposal is already in the store. */
    private val stored: suspend () -> Boolean,
) : AdkRunAssembly() {
    /** Whether the run really failed. A test that claims it did has to see it. */
    var failed = false
        private set

    override fun runGraph(
        root: Node,
        request: AdkRunRequest,
        plugins: List<Plugin>,
    ): Flow<Event> =
        delegate.runGraph(root, request, plugins).onEach {
            if (stored()) {
                failed = true
                error("the run failed after the proposal was created")
            }
        }
}
