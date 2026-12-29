package com.singularity.todo.core.adk.graph

import co.touchlab.kermit.Logger
import com.google.adk.kt.types.Content
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import com.singularity.todo.core.adk.AdkRunAssembly
import com.singularity.todo.core.adk.AdkRunRequest
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionOutcome
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionWorkflow
import com.singularity.todo.feature.ai.decomposition.TaskPlanSource
import com.singularity.todo.feature.ai.prompts.Prompts
import com.singularity.todo.feature.ai.tools.DecomposeTaskOutput
import com.singularity.todo.feature.ai.tools.proposalItems
import com.singularity.todo.feature.ai.tools.proposeChange
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposedTask
import com.singularity.todo.feature.proposals.domain.model.ReadResult
import com.singularity.todo.feature.proposals.domain.model.TaskValue
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/**
 * The decomposition of a task, run as a graph of typed nodes.
 *
 * ## What the operation is
 *
 * Two steps and a decision between them: ask the model for a plan of sub-tasks, and -- when the
 * plan names some -- propose every sub-task of it in one proposal the user decides about. The
 * steps are ordered and the second depends on what the first found, which is the shape a graph
 * owns (ADR `2026-12-23-typed-adk-graph-workflows.md`).
 *
 * ## What is whose
 *
 * The runtime owns the graph: the edges, the routing, the scheduler, the run's lifecycle, its
 * cancellation and the retrying of a node. The app owns what the graph is made of: the steps,
 * the ports they call, the plan and the proposal. The boundary is the app's own types --
 * [TaskDecompositionRequest] in, [TaskDecompositionOutcome] out -- and no type of the runtime's
 * shape reaches them.
 *
 * ## What the graph never does
 *
 * It never applies anything. The only change the operation makes is a proposal, and a proposal
 * waits for the user (ADR `2026-12-23-typed-adk-graph-workflows.md`, and #3896 for the write
 * safety the whole surface rests on). The node that creates it is never tried again, so a run
 * cannot leave two proposals of the same plan behind.
 *
 * ## Where the result of a run is fixed
 *
 * The proposal is the one thing the user sees, and it is fixed the moment it is stored: the
 * result that says so is recorded there and then, and not at the end of the graph. A run that
 * fails after that does not take the proposal back, and it does not answer that there is nothing
 * to propose. What a run leaves behind is the proposal and nothing else: no task is created
 * until the user confirms it.
 *
 * A stop is not a failure to work around. A cancellation travels on as itself, and a cancelled
 * run answers nothing at all rather than an empty plan -- and the proposal it had already stored
 * stays where it is: a stop is not a rollback.
 *
 * ## Whose the run is
 *
 * One run belongs to one identity. The identity is picked when the operation starts, and it does
 * not move while the run is in flight: the model call can take a while, and the user may switch
 * the active profile while it is in flight, but the run that was started belongs to the profile it
 * was started in. The proposal is written under that identity -- the one the run was started with
 * -- and not under the one that happens to be active when the answer arrives.
 */
internal class AdkTaskDecompositionWorkflow(
    private val completion: CompletionPort,
    private val models: ModelResolver,
    private val proposals: ProposalRepository,
    private val currentUser: ProfileAwareCurrentUser,
    private val clock: Clock,
    private val runs: AdkRunAssembly,
    private val policies: NodePolicies = NodePolicies.Default,
) : TaskDecompositionWorkflow {
    @Suppress("TooGenericExceptionCaught") // see the KDoc: a failed run is answered with an empty plan
    override suspend fun decompose(request: TaskDecompositionRequest): TaskDecompositionOutcome {
        // The identity of the run is picked once, here, and it is the identity the whole run
        // belongs to. The model call that follows can take a while, and the user may switch the
        // active profile while it is in flight; a run that read the profile again at the write
        // would put the proposal of one profile into another.
        val userId = currentUser.scopedUserId.value
        val run = DecompositionRun(userId)
        return try {
            runs
                .runGraph(
                    root = graph(run),
                    request =
                        AdkRunRequest(
                            userId = userId.value,
                            message = json.encodeToString(TaskDecompositionRequest.serializer(), request),
                        ),
                ).toList()
            run.outcome ?: run.committed ?: TaskDecompositionOutcome(error = EMPTY_PLAN)
        } catch (cancelled: CancellationException) {
            // A cancelled run is not an empty plan: the caller asked to stop, and a stop that
            // answers "there is nothing to propose" would hide the cancellation. A proposal
            // that was stored before the stop stays where it is: a stop is not a rollback.
            throw cancelled
        } catch (failure: Exception) {
            // The model could not be reached, or the run failed for another reason. The tool has
            // always answered such a run with an empty plan, and the caller falls back to a
            // plan of its own. The failure is logged, because a swallowed failure is a failure
            // nobody can look for afterwards. A run that committed a proposal before it failed
            // is the one exception: the proposal is the user's, and the result that says so
            // was recorded when it was committed. A fatal error of the JVM is not an ordinary
            // failure of the run and is not answered here: it travels on, because answering it
            // with an empty plan would hide it behind a run that merely could not reach the
            // model.
            Logger.withTag(TAG).w(failure) { "the decomposition graph failed" }
            run.committed ?: TaskDecompositionOutcome(planSource = TaskPlanSource.EMPTY, error = EMPTY_PLAN)
        }
    }

    /**
     * The graph, with its nodes and its edges.
     *
     * Every node is typed: what it takes and what it gives is in its signature, and the value
     * that crosses an edge is checked against the type on both sides. The route a node emits
     * selects the edge that follows it, and the branch that is not taken does not run.
     */
    private fun graph(run: DecompositionRun) =
        workflow(WORKFLOW_NAME) {
            val plan =
                node<Content, DecompositionPlan>(
                    name = PLAN,
                    description = "Ask the model for a plan of sub-tasks.",
                    config = policies.model.toNodeConfig(),
                ) { _, input ->
                    val request = json.decodeFromString(TaskDecompositionRequest.serializer(), textOf(input))
                    val titles = planTitles(request)
                    DecompositionPlan(
                        request = request,
                        titles = titles.take(CAP),
                        dropped = (titles.size - CAP).coerceAtLeast(0),
                    )
                }
            val decide =
                node<DecompositionPlan, DecompositionPlan>(
                    name = DECIDE,
                    description = "Choose the branch: a plan to propose, or nothing to propose.",
                    config = policies.readOnly.toNodeConfig(),
                ) { context, plan ->
                    context.routes =
                        listOf(
                            if (plan.titles.isEmpty()) Route.Tag(EMPTY_ROUTE) else Route.Tag(FOUND_ROUTE),
                        )
                    plan
                }
            val propose =
                node<DecompositionPlan, TaskDecompositionOutcome>(
                    name = PROPOSE,
                    description = "Propose every sub-task of the plan in one proposal.",
                    config = policies.proposal.toNodeConfig(),
                ) { _, plan ->
                    // The proposal is created once. A node that runs again after the proposal
                    // was committed hands the committed result back instead of leaving the user
                    // a second proposal of the same plan.
                    run.committed ?: proposePlan(run, plan)
                }
            // A route selects one branch: the edge whose route the node emits fires, and the
            // branch it does not select does not run. The branch that found nothing still has
            // to give the terminal node the same type it gives it on the other branch, so the
            // empty branch needs a node of its own.
            val nothing =
                node<DecompositionPlan, TaskDecompositionOutcome>(
                    name = NOTHING,
                    description = "The plan named no sub-tasks: there is nothing to propose.",
                    config = policies.readOnly.toNodeConfig(),
                ) { _, plan ->
                    TaskDecompositionOutcome(
                        planSource = TaskPlanSource.EMPTY,
                        error = priorityError(plan) ?: EMPTY_PLAN,
                    )
                }
            val report =
                node<TaskDecompositionOutcome, TaskDecompositionOutcome>(
                    name = REPORT,
                    description = "Report what the decomposition produced.",
                    config = policies.readOnly.toNodeConfig(),
                ) { _, outcome ->
                    run.outcome = outcome
                    outcome
                }

            Start then plan
            plan then decide
            decide.route {
                FOUND_ROUTE then propose
                otherwise(nothing)
            }
            propose then report
            nothing then report
        }

    /**
     * The sub-tasks the model named.
     *
     * A failure that means "not now" travels on as a [TransientNodeFailure], and the runtime
     * may try the node again. A failure that means "not ever" travels on as itself, and the
     * node is not tried again.
     */
    private suspend fun planTitles(request: TaskDecompositionRequest): List<String> {
        val text =
            asTransient {
                completion
                    .complete(
                        messages =
                            listOf(
                                ChatMessage.System(Prompts.decomposeTaskSystem),
                                ChatMessage.User(Prompts.decomposeTaskUser(request.title, request.description)),
                            ),
                        model = models.resolve(),
                    ).text
            }
        return parsePlan(text)
    }

    /**
     * The sub-tasks of the model's answer.
     *
     * The answer is a JSON object with a `subTasks` array; a model that answered in plain text
     * is read line by line, which is what the tool has always done.
     */
    private fun parsePlan(text: String): List<String> =
        runCatching {
            json.decodeFromString(DecomposeTaskOutput.serializer(), text).subTasks
        }.getOrElse { _ ->
            text
                .lines()
                .filter { line -> line.isNotBlank() && !line.startsWith("[") && !line.startsWith("]") }
                .map { line ->
                    line
                        .trim()
                        .removePrefix("- ")
                        .removePrefix("* ")
                        .removeSurrounding("\"")
                }
        }

    /**
     * The proposal of the plan.
     *
     * Nothing is created: the proposal holds the sub-tasks and the user decides about them. The
     * ids of the items are the ids the tasks *will* have, so the proposal and the tasks agree
     * on what they are.
     */
    private suspend fun proposePlan(
        run: DecompositionRun,
        plan: DecompositionPlan,
    ): TaskDecompositionOutcome {
        val priority =
            when (val read = TaskValue.readPriority(plan.request.priority)) {
                is ReadResult.Ok -> {
                    read.value
                }

                is ReadResult.Rejected -> {
                    return TaskDecompositionOutcome(
                        planSource = TaskPlanSource.MODEL,
                        error = read.reason,
                    )
                }
            }
        val kinds =
            plan.titles.map { title ->
                ProposalItemKind.CreateTask(
                    ProposedTask(
                        title = title,
                        description = null,
                        priority = priority,
                        kind = TaskKind.Task,
                        projectId = plan.request.projectId,
                        parentTaskId = plan.request.parentTaskId,
                        tagIds = plan.request.tagIds,
                    ),
                )
            }
        val ids = plan.titles.map { TaskId.generate().value }
        val items =
            proposalItems(kinds, ids.firstOrNull().orEmpty())
                .mapIndexed { index, item -> item.copy(targetId = ids[index]) }

        val result =
            proposeChange(
                proposals = proposals,
                // The identity of the run, not the identity that is active now: the run was
                // started in one profile and it belongs to that one to its end.
                userId = run.userId,
                clock = clock,
                items = items,
                targetId = plan.request.parentTaskId ?: ids.first(),
            )

        val outcome =
            TaskDecompositionOutcome(
                proposalCreated = result.isSuccess,
                proposalId =
                    result
                        .getOrNull()
                        ?.id
                        ?.value
                        .orEmpty(),
                proposedTaskCount = items.size,
                planSource = TaskPlanSource.MODEL,
                error =
                    result.exceptionOrNull()?.message
                        ?: if (plan.dropped > 0) "Dropped ${plan.dropped} subtasks (cap $CAP)." else null,
            )

        // The commit point of the operation: the proposal is stored, and the result that says
        // so is recorded here and not at the end of the graph. A run that fails after this --
        // at the terminal node, or by a stop -- must not answer that there is nothing to
        // propose, and must not create the proposal a second time.
        if (outcome.proposalCreated) {
            run.committed = outcome
        }
        return outcome
    }

    /** Why the priority of the request does not read, when it does not read. */
    private fun priorityError(plan: DecompositionPlan): String? =
        (TaskValue.readPriority(plan.request.priority) as? ReadResult.Rejected)?.reason

    /** The text of a message, which is where the request travels. */
    private fun textOf(content: Content): String = content.parts.joinToString("") { it.text.orEmpty() }

    /**
     * What one run of the graph produced, read by the graph's own run.
     *
     * @param userId the identity the run belongs to. It is picked once, when the run starts, and
     *   it does not change while the run is in flight.
     */
    private class DecompositionRun(val userId: UserId) {
        /** The result the terminal node produced. */
        var outcome: TaskDecompositionOutcome? = null

        /**
         * The result the proposal creation committed.
         *
         * It is recorded the moment the proposal is stored, so that a run which fails after
         * that does not lose the proposal the user already holds.
         */
        var committed: TaskDecompositionOutcome? = null
    }

    private companion object {
        val json = Json

        const val TAG = "TaskDecomposition"

        /** The name of the graph. A node path carries it, so it holds no `.`, `@` or `/`. */
        const val WORKFLOW_NAME = "sing_task_decomposition"

        /** How many sub-tasks a plan may hold. The rest are dropped, and the drop is reported. */
        const val CAP = 20

        const val PLAN = "plan"
        const val DECIDE = "decide"
        const val PROPOSE = "propose"
        const val NOTHING = "nothing_to_propose"
        const val REPORT = "report"

        /** The route the branch that found something takes. */
        const val FOUND_ROUTE = "found"

        /** The route the branch that found nothing takes. It selects the default edge. */
        const val EMPTY_ROUTE = "empty"

        /** What the operation says when the model named no sub-task. */
        const val EMPTY_PLAN = "The plan was empty, so there is nothing to propose."
    }
}

/**
 * What the plan step found.
 *
 * The plan holds the request it answers and the sub-tasks it names. It is the app's own type,
 * so the edge between the two steps is checked on both sides.
 */
@Serializable
internal data class DecompositionPlan(
    /** The request the plan answers. */
    val request: TaskDecompositionRequest,
    /** The sub-tasks the plan names. Empty when it names none. */
    val titles: List<String>,
    /** How many sub-tasks the plan named beyond the cap. */
    val dropped: Int,
)
