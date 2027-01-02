package com.singularity.todo.core.adk.graph

import com.singularity.todo.core.adk.AdkRunAssembly
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionOutcome
import com.singularity.todo.feature.ai.decomposition.TaskPlanSource
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.ProposalItemStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The decomposition, run as a graph of typed nodes.
 *
 * ## What is under test
 *
 * The operation the app runs -- ask the model for a plan of sub-tasks, propose every sub-task of
 * it in one proposal the user decides about -- is a graph of five nodes. These tests drive the
 * real graph, with the real ports behind it, and assert on what the user's data holds after the
 * run:
 *
 * - the plan is proposed and nothing is created;
 * - the branch that found nothing proposes nothing;
 * - a failure of the model leaves nothing behind;
 * - a failed model call is not tried again by the node: the retry of it is the transport's;
 * - a cancelled run is neither retried nor answered;
 * - a node that runs too long is stopped;
 * - the proposal is offered once, whatever the model did before it;
 * - a proposal that was not stored is not counted as proposed;
 * - a run that fails after the proposal was created keeps the proposal;
 * - a cancelled run keeps the proposal it had already stored, and leaves none when it
 *   was stopped before the proposal was stored.
 * - a profile that is switched while the model answers does not move the proposal;
 * - two runs at the same time do not share their state;
 * - a fatal error of the JVM is not answered as an empty plan.
 *
 * ## Why this lane is the JVM's
 *
 * The graph is the runtime's, and the runtime runs on the JVM and on Android alike. The tests
 * drive the real runner and the real graph, so they are where the runtime's own behaviour -- the
 * order of the nodes, the branch, the timeout, the cancellation -- is seen working; running
 * them on a phone would run the same claims on a slower machine. The phone's part of the claim
 * is that the app builds and starts, which the Android build answers.
 */
@Tag("fast")
class AdkTaskDecompositionWorkflowTest {
    /** The world the decomposition runs in: the user's data and the ports behind it. */
    private val world = DecompositionWorld()

    private val proposals get() = world.proposals

    private val tasks get() = world.tasks

    private val apply get() = world.apply

    private val user get() = world.user

    // ─── The proposal ─────────────────────────────────────────────────────────────

    @Test
    fun `the plan is proposed and nothing is created`() =
        runTest {
            val outcome = world.workflow().decompose(world.request())

            assertTrue(outcome.proposalCreated, "the plan was proposed: ${outcome.error}")
            assertTrue(outcome.proposalId.isNotBlank(), "the proposal is named, so the user can find it")
            assertEquals(2, outcome.proposedTaskCount, "the plan holds two sub-tasks")
            assertEquals(TaskPlanSource.MODEL, outcome.planSource, "the plan came from the model")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")

            val stored = proposals.watchProposal(ProposalId(outcome.proposalId)).first()
            assertNotNull(stored, "the proposal is in the store")
            assertEquals(2, stored.items.size, "one change per sub-task")
            assertTrue(
                stored.items.all { it.status == ProposalItemStatus.Pending },
                "every sub-task waits for the user",
            )
        }

    @Test
    fun `confirming the proposal creates the planned tasks`() =
        runTest {
            val outcome = world.workflow().decompose(world.request())

            itemIds(outcome.proposalId).forEach { itemId ->
                val result = apply.confirm(itemId, user)
                assertTrue(result.isSuccess, "the confirmation succeeded: ${result.exceptionOrNull()?.message}")
            }

            val titles =
                tasks.tasks.value.values
                    .map { it.title }
                    .sorted()
            assertEquals(listOf("Buy bread", "Buy milk"), titles, "the planned tasks are in the user's list")
            assertTrue(
                tasks.tasks.value.values
                    .all { it.userId == user },
                "the tasks belong to the user who confirmed them",
            )
        }

    @Test
    fun `declining the proposal creates nothing`() =
        runTest {
            val outcome = world.workflow().decompose(world.request())

            val ids = itemIds(outcome.proposalId)
            ids.forEach { itemId ->
                val result = apply.reject(itemId, user, reason = "too many tasks")
                assertTrue(result.isSuccess, "the refusal succeeded: ${result.exceptionOrNull()?.message}")
            }

            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
            assertTrue(
                ids.all { proposals.getItem(it)?.status == ProposalItemStatus.Rejected },
                "every sub-task was refused, not left pending",
            )
        }

    // ─── The branches ─────────────────────────────────────────────────────────────

    @Test
    fun `the branch that found nothing proposes nothing`() =
        runTest {
            val completion = ScriptedCompletion(answer = """{"subTasks":[]}""")

            val outcome = world.workflow(completion).decompose(world.request())

            assertFalse(outcome.proposalCreated, "there was nothing to propose")
            assertEquals(TaskPlanSource.EMPTY, outcome.planSource, "the plan named no sub-task")
            assertEquals(0, outcome.proposedTaskCount, "there is no plan, so there is nothing to propose")
            assertEquals(
                "The plan was empty, so there is nothing to propose.",
                outcome.error,
                "the tool says why there is nothing",
            )
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a plan of more than twenty sub-tasks is cut and the cut is reported`() =
        runTest {
            val plan = (1..25).joinToString(",") { """"Sub-task $it"""" }
            val completion = ScriptedCompletion(answer = """{"subTasks":[$plan]}""")

            val outcome = world.workflow(completion).decompose(world.request())

            assertEquals(20, outcome.proposedTaskCount, "the plan is cut at twenty sub-tasks")
            assertEquals("Dropped 5 subtasks (cap 20).", outcome.error, "the cut is reported")
            assertTrue(outcome.proposalCreated, "the rest of the plan is proposed: ${outcome.error}")
        }

    @Test
    fun `a priority that does not read is refused and nothing is proposed`() =
        runTest {
            val outcome =
                world.workflow().decompose(
                    world.request().copy(priority = "urgent-ish"),
                )

            assertFalse(outcome.proposalCreated, "nothing was proposed: ${outcome.error}")
            assertNotNull(outcome.error, "the tool says why: ${outcome.error}")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    // ─── The failures ─────────────────────────────────────────────────────────────

    @Test
    fun `a model that cannot be reached proposes nothing`() =
        runTest {
            val completion =
                ScriptedCompletion(
                    failure = LlmFailure(LlmFailure.Kind.UNAUTHORIZED, message = "no api key"),
                    failures = Int.MAX_VALUE,
                )

            val outcome = world.workflow(completion).decompose(world.request())

            assertFalse(outcome.proposalCreated, "no proposal was made: ${outcome.error}")
            assertEquals(TaskPlanSource.EMPTY, outcome.planSource, "the tool says where the plan did not come from")
            assertEquals(0, outcome.proposedTaskCount, "there is no plan, so there is nothing to propose")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a failed model call is not tried again by the node`() =
        runTest {
            val completion =
                ScriptedCompletion(
                    failure = LlmFailure(LlmFailure.Kind.NETWORK, message = "the endpoint is unreachable"),
                    failures = Int.MAX_VALUE,
                )

            val outcome = world.workflow(completion).decompose(world.request())

            assertEquals(
                1,
                completion.calls.get(),
                "the node asked once: the retry of a failed call is the transport's",
            )
            assertFalse(outcome.proposalCreated, "no proposal was made: ${outcome.error}")
            assertEquals(TaskPlanSource.EMPTY, outcome.planSource, "there was no plan")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a failure that means not ever is not tried again`() =
        runTest {
            val completion =
                ScriptedCompletion(
                    failure = LlmFailure(LlmFailure.Kind.UNAUTHORIZED, message = "the key was refused"),
                    failures = Int.MAX_VALUE,
                )

            world.workflow(completion).decompose(world.request())

            assertEquals(1, completion.calls.get(), "the node was tried once: a refused key stays refused")
        }

    @Test
    fun `a node that runs too long is stopped`() =
        runTest {
            val completion = ScriptedCompletion(wait = true)
            val policies =
                NodePolicies.Default.copy(model = 300.milliseconds)

            val outcome = world.workflow(completion, policies).decompose(world.request())

            assertFalse(outcome.proposalCreated, "a node that ran out of time proposes nothing")
            assertEquals(1, completion.calls.get(), "the timed-out attempt was not tried again")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a cancelled run is neither retried nor answered`() =
        runTest {
            val completion = ScriptedCompletion(wait = true)
            val job = launch { world.workflow(completion).decompose(world.request()) }

            completion.started.await()
            job.cancelAndJoin()

            assertEquals(1, completion.calls.get(), "the cancelled attempt was not tried again")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a cancellation is not an empty plan`() =
        runTest {
            val completion = ScriptedCompletion(wait = true)
            var outcome: TaskDecompositionOutcome? = null

            val job = launch { outcome = world.workflow(completion).decompose(world.request()) }
            completion.started.await()
            job.cancelAndJoin()

            assertEquals(null, outcome, "the cancelled run answered nothing: a stop is not an empty plan")
        }

    @Test
    fun `the proposal is offered once, whatever the model did before it`() =
        runTest {
            var saves = 0
            proposals.beforeSave = {
                saves++
                error("the store is closed")
            }

            val outcome = world.workflow().decompose(world.request())

            assertEquals(1, saves, "the proposal was offered once")
            assertFalse(outcome.proposalCreated, "the proposal was not stored")
            assertEquals("the store is closed", outcome.error, "the tool says why")
            assertTrue(storedProposals().isEmpty(), "no proposal is in the store: ${storedProposals()}")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a proposal that was not stored is not counted as proposed`() =
        runTest {
            proposals.beforeSave = { error("the store is closed") }

            val outcome = world.workflow().decompose(world.request())

            assertFalse(outcome.proposalCreated, "the proposal was not stored")
            assertEquals(0, outcome.proposedTaskCount, "there is no proposal, so there is nothing to propose")
            assertEquals("the store is closed", outcome.error, "the tool says why")
        }

    @Test
    fun `a proposal that was stored is not lost when the store fails after the write`() =
        runTest {
            // The write and the answer about it are two moments: the proposal is in the
            // store, and the store fails before it says so. The proposal is the user's, and
            // it must not be reported as missing.
            proposals.afterSave = { error("the store closed after the write") }

            val outcome = world.workflow().decompose(world.request())

            assertTrue(
                outcome.proposalCreated,
                "the proposal the store holds is not lost: ${outcome.error}",
            )
            assertTrue(outcome.proposalId.isNotBlank(), "the proposal is named, so the user can find it")
            assertEquals(2, outcome.proposedTaskCount, "the plan holds two sub-tasks")
            assertEquals(1, storedProposals().size, "the store holds one proposal: ${storedProposals()}")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `the propose node does not propose twice in one run`() =
        runTest {
            val workflow = world.workflow()
            val run = DecompositionRun(user)
            val plan =
                DecompositionPlan(
                    request = world.request(),
                    titles = listOf("Buy milk", "Buy bread"),
                    dropped = 0,
                )

            val first = workflow.proposeOnce(run, plan)
            val second = workflow.proposeOnce(run, plan)

            assertTrue(first.proposalCreated, "the proposal was stored: ${first.error}")
            assertEquals(first, second, "the second attempt hands the stored result back")
            assertEquals(1, storedProposals().size, "the store holds one proposal: ${storedProposals()}")
        }

    // ─── The commit of the proposal ───────────────────────────────────────────────────────

    @Test
    fun `a run that fails after the proposal was created does not lose the proposal`() =
        runTest {
            // The run fails where the proposal was already stored: the run's own event
            // stream breaks right after the proposal was created, and the run ends before
            // it has published its result.
            val failing =
                FailingAfterProposal(AdkRunAssembly()) {
                    proposals.watchWaitingProposals().first().isNotEmpty()
                }

            val outcome = world.workflow(runs = failing).decompose(world.request())

            assertTrue(failing.failed, "the run really failed after the proposal was created")
            assertTrue(outcome.proposalCreated, "the proposal the run created is not lost: ${outcome.error}")
            assertTrue(outcome.proposalId.isNotBlank(), "the proposal is named, so the user can find it")
            assertEquals(2, outcome.proposedTaskCount, "the plan holds two sub-tasks")
            assertEquals(1, storedProposals().size, "the store holds the one proposal of the run")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a run that is cancelled before the proposal is stored leaves no proposal`() =
        runTest {
            val atTheWrite = CompletableDeferred<Unit>()
            proposals.beforeSave = {
                atTheWrite.complete(Unit)
                awaitCancellation()
            }
            val completion = ScriptedCompletion()

            val job = launch { world.workflow(completion).decompose(world.request()) }
            atTheWrite.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled, "the cancellation travelled on as itself")
            assertTrue(storedProposals().isEmpty(), "no proposal is in the store: ${storedProposals()}")
            assertEquals(1, completion.calls.get(), "the cancelled run was not tried again")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `a run that is cancelled after the proposal is stored keeps the proposal`() =
        runTest {
            val afterTheWrite = CompletableDeferred<Unit>()
            proposals.afterSave = {
                afterTheWrite.complete(Unit)
                awaitCancellation()
            }
            val completion = ScriptedCompletion()

            val job = launch { world.workflow(completion).decompose(world.request()) }
            afterTheWrite.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled, "the cancellation travelled on as itself")
            assertEquals(1, storedProposals().size, "the proposal the run had stored is still there")
            assertEquals(1, completion.calls.get(), "the cancelled run was not tried again")
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    @Test
    fun `the same request runs the same way every time`() =
        runTest {
            val first = world.workflow().decompose(world.request())
            val second = world.workflow().decompose(world.request())

            assertEquals(first.proposedTaskCount, second.proposedTaskCount, "the same plan both times")
            assertEquals(first.planSource, second.planSource, "the same source both times")
        }

    @Test
    fun `a run that is replayed proposes again, because the workflow keeps no memory across runs`() =
        runTest {
            // The memory of a run is the run's own: a second run names its own proposal,
            // and the store holds both of them. What protects a repeated *write* of the
            // same proposal is the repository's, not this operation's.
            world.workflow().decompose(world.request())
            world.workflow().decompose(world.request())

            assertEquals(
                2,
                storedProposals().size,
                "each run proposed on its own, and the user decides about both: ${storedProposals()}",
            )
        }

    @Test
    fun `two runs at the same time do not share their state`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val firstCompletion = ScriptedCompletion(gate = release)
            val secondCompletion = ScriptedCompletion(gate = release)

            val first = async { world.workflow(firstCompletion).decompose(world.request()) }
            val second = async { world.workflow(secondCompletion).decompose(world.request()) }
            firstCompletion.started.await()
            secondCompletion.started.await()
            release.complete(Unit)

            val outcomes = listOf(first.await(), second.await())

            assertTrue(
                outcomes.all { it.proposalCreated },
                "both runs proposed: ${outcomes.map { it.error }}",
            )
            assertTrue(
                outcomes.all { it.proposedTaskCount == 2 },
                "each run counted its own sub-tasks: ${outcomes.map { it.proposedTaskCount }}",
            )
            assertEquals(2, storedProposals().size, "each run proposed its own: ${storedProposals()}")
            assertEquals(
                2,
                storedProposals().map { it.id }.toSet().size,
                "the two runs named two proposals: ${storedProposals().map { it.id }}",
            )
        }

    // ─── Whose the run is ───────────────────────────────────────────────────────────────

    @Test
    fun `switching the profile while the model answers does not move the proposal`() =
        runTest {
            // The model is asked and its answer is held, so the world can move under the run:
            // the profile is switched while the model is still thinking.
            val release = CompletableDeferred<Unit>()
            val completion = ScriptedCompletion(gate = release)
            val otherProfile = UserId("other-profile/test-user")

            val run = async { world.workflow(completion).decompose(world.request()) }
            completion.started.await()
            world.currentUser.switchScopeTo(otherProfile)
            release.complete(Unit)
            val outcome = run.await()

            assertTrue(outcome.proposalCreated, "the plan was proposed: ${outcome.error}")
            val stored = storedProposals()
            assertEquals(1, stored.size, "the run proposed once: $stored")
            assertEquals(
                user,
                stored.single().userId,
                "the proposal belongs to the profile the run was started in, not to the one that is active now",
            )
            assertTrue(tasks.tasks.value.isEmpty(), "nothing was created: ${tasks.tasks.value.keys}")
        }

    // ─── What a failure of the run is ───────────────────────────────────────────────────

    @Test
    fun `a fatal error of the JVM is not answered as an empty plan`() =
        runTest {
            val failing = FatalRun(AssertionError("the JVM gave up"))

            assertFailsWith<AssertionError> {
                world.workflow(runs = failing).decompose(world.request())
            }

            assertTrue(storedProposals().isEmpty(), "nothing was proposed: ${storedProposals()}")
        }

    private suspend fun itemIds(proposalId: String): List<ProposalItemId> =
        requireNotNull(
            proposals.watchProposal(ProposalId(proposalId)).first()?.items,
        ).map { it.id }

    /** The proposals the store holds, waiting for the user to decide about them. */
    private suspend fun storedProposals(): List<AiProposal> = proposals.watchWaitingProposals().first()
}
