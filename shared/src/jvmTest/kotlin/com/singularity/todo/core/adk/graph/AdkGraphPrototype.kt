package com.singularity.todo.core.adk.graph

import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import com.singularity.todo.core.adk.AdkNames
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.AgentPlanStep
import com.singularity.todo.core.llm.PlanStepStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The prototype of a typed ADK graph workflow, behind the app's own contract.
 *
 * ## What this is
 *
 * A spike (#3895) on ADK's graph workflow API: a small graph with a sequential chain and one
 * conditional branch, typed at every edge, built with ADK's own workflow DSL and run through ADK's
 * own runner. The graph it builds is the shape a real compound operation would have:
 *
 * Start -> extract -> decide --("found")--> propose --> report
 *                    \--("empty")--> nothing --> report
 *
 * The operation it stands for is *"read a note, find the actions in it, propose them as tasks"* --
 * the one compound operation in the app whose steps are genuinely ordered and whose second step
 * depends on what the first one found.
 *
 * ## What is whose
 *
 * ADK owns the graph: the edges, the routing, the scheduler, the run's lifecycle and its
 * cancellation. The app owns everything the graph is made of: the steps themselves, the ports they
 * call, the plan the reader sees and the result it gets. The boundary is the app's own types --
 * [GraphRequest] in, [GraphOutcome] out -- and no ADK type reaches them.
 *
 * The ports ([GraphActionSource], [GraphProposalSink]) are the app's, and they are narrow on
 * purpose: a node calls a port, and a port is the only thing that can touch the user's data. A
 * workflow node therefore *cannot* apply a proposal -- the port that applies one is not in reach of
 * the graph (see #3896).
 *
 * ## What the spike is allowed to be
 *
 * This is a prototype, not a feature: nothing in the app calls it, and no production operation
 * runs on it yet. The verdict it supports -- GO or NO-GO -- is in ADR
 * `2026-12-23-typed-adk-graph-workflows.md`.
 *
 * It therefore lives in the test sources. The app's own graph -- the decomposition of a task
 * -- is the production one, and the spike is kept here as the evidence the verdict was based
 * on: a prototype that ships in the app is a runtime nobody calls.
 */
internal class AdkGraphPrototype(private val source: GraphActionSource, private val sink: GraphProposalSink) {
    /**
     * Runs the graph and answers what it produced.
     *
     * @throws IllegalStateException when the graph finished without producing an outcome, which
     *   would mean a node returned nothing the terminal node could report.
     */
    suspend fun execute(request: GraphRequest): GraphOutcome {
        val run = GraphRun()
        events(request, run).toList()
        return requireNotNull(run.outcome) { "the graph finished without an outcome" }
    }

    /**
     * Runs the graph and reports it in the app's own vocabulary.
     *
     * The app's [AgentEvent]s are enough for a graph: a node that finishes is a step of the plan,
     * the result is text, and the end of the run is the end of the turn. Nothing about the graph's
     * shape -- its nodes, its edges, its routes -- reaches the reader.
     *
     * A failed graph ends the flow without a completion event: the turn did not finish, and the
     * absence of the completion event is what says so.
     */
    fun stream(request: GraphRequest): Flow<AgentEvent> =
        flow {
            val run = GraphRun()
            val plan = planSteps()
            val finished = mutableSetOf<String>()

            events(request, run).collect { event ->
                val node = event.nodeInfo?.name ?: return@collect
                val step = STEP_BY_NODE[node] ?: return@collect
                if (!finished.add(node)) return@collect
                val index = plan.indexOfFirst { it.title == step.title }
                if (index >= 0) {
                    plan[index] = plan[index].copy(status = PlanStepStatus.COMPLETED)
                    plan.getOrNull(index + 1)?.let { next ->
                        plan[plan.indexOf(next)] = next.copy(status = PlanStepStatus.IN_PROGRESS)
                    }
                    emit(AgentEvent.PlanUpdated(plan.toList()))
                }
            }

            val outcome = requireNotNull(run.outcome) { "the graph finished without an outcome" }
            emit(AgentEvent.TextDelta(summaryOf(outcome)))
            emit(AgentEvent.TurnCompleted)
        }

    /**
     * The graph's own events.
     *
     * The run is ADK's: the graph is the root of an [App], the runner drives it, and the events
     * are ADK's. The app reads them and answers in its own vocabulary.
     */
    private fun events(
        request: GraphRequest,
        run: GraphRun,
    ): Flow<Event> {
        val runner = InMemoryRunner(App(appName = AdkNames.APP, rootNode = graph(run)))
        return runner.runAsync(
            userId = AdkNames.USER,
            sessionId = SESSION_ID,
            newMessage =
                Content.fromText(
                    Role.USER,
                    json.encodeToString(GraphRequest.serializer(), request),
                ),
        )
    }

    /**
     * The graph, with its nodes and its edges.
     *
     * Every node is typed: what it takes and what it gives is in its signature, and the value
     * that crosses an edge is checked against the type on both sides. The route a node emits
     * selects the edge that follows it, and the branch that is not taken does not run.
     */
    private fun graph(run: GraphRun) =
        workflow(WORKFLOW_NAME) {
            val extract =
                node<Content, GraphActions>(EXTRACT) { _, input ->
                    val request = json.decodeFromString(GraphRequest.serializer(), textOf(input))
                    GraphActions(titles = source.actions(request.noteId))
                }
            val decide =
                node<GraphActions, GraphActions>(DECIDE) { context, actions ->
                    context.routes =
                        listOf(
                            if (actions.titles.isEmpty()) Route.Tag(EMPTY_ROUTE) else Route.Tag(FOUND_ROUTE),
                        )
                    actions
                }
            val propose =
                node<GraphActions, GraphOutcome>(PROPOSE) { _, actions ->
                    GraphOutcome(
                        proposalId = sink.propose(actions.titles),
                        proposedCount = actions.titles.size,
                    )
                }
            // A route selects one branch: the edge whose route the node emits fires, and the
            // branch it does not select does not run. The branch that found nothing still has to
            // give the terminal node the same type it gives it on the other branch, so the empty
            // branch needs a node of its own -- the one that produces the empty outcome the shared
            // terminal node reads.
            val nothing =
                node<GraphActions, GraphOutcome>(NOTHING) { _, _ ->
                    GraphOutcome(proposalId = null, proposedCount = 0)
                }
            val report =
                node<GraphOutcome, GraphOutcome>(REPORT) { _, outcome ->
                    run.outcome = outcome
                    outcome
                }

            Start then extract
            extract then decide
            decide.route {
                FOUND_ROUTE then propose
                otherwise(nothing)
            }
            propose then report
            nothing then report
        }

    /** The plan the reader sees, in the order the graph runs it. */
    private fun planSteps(): MutableList<AgentPlanStep> =
        listOf(
            AgentPlanStep(STEP_FIND, PlanStepStatus.PENDING),
            AgentPlanStep(STEP_PROPOSE, PlanStepStatus.PENDING),
            AgentPlanStep(STEP_REPORT, PlanStepStatus.PENDING),
        ).toMutableList()

    /** What the run produced, in a sentence. */
    private fun summaryOf(outcome: GraphOutcome): String =
        if (outcome.proposedCount == 0) {
            "Nothing to propose."
        } else {
            "Proposed ${outcome.proposedCount} task(s)."
        }

    /** The text of a message, which is where the request travels. */
    private fun textOf(content: Content): String = content.parts.joinToString("") { it.text.orEmpty() }

    /** The result the terminal node produced, read by the graph's own run. */
    private class GraphRun {
        var outcome: GraphOutcome? = null
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        /** The name of the graph. A node path carries it, so it holds no `.`, `@` or `/`. */
        const val WORKFLOW_NAME = "sing_compound_operation"

        /** The session the prototype's runs belong to. The prototype keeps no memory between them. */
        const val SESSION_ID = "graph_prototype"

        const val EXTRACT = "extract"
        const val DECIDE = "decide"
        const val PROPOSE = "propose"
        const val NOTHING = "nothing_to_propose"
        const val REPORT = "report"

        /** The route the branch that found something takes. */
        const val FOUND_ROUTE = "found"

        /** The route the branch that found nothing takes. It selects the default edge. */
        const val EMPTY_ROUTE = "empty"

        const val STEP_FIND = "Find the actions in the note"
        const val STEP_PROPOSE = "Propose the actions as tasks"
        const val STEP_REPORT = "Report what was proposed"

        /** Which node finishes which step of the plan the reader sees. */
        val STEP_BY_NODE: Map<String, AgentPlanStep> =
            mapOf(
                EXTRACT to AgentPlanStep(STEP_FIND, PlanStepStatus.PENDING),
                PROPOSE to AgentPlanStep(STEP_PROPOSE, PlanStepStatus.PENDING),
                NOTHING to AgentPlanStep(STEP_PROPOSE, PlanStepStatus.PENDING),
                REPORT to AgentPlanStep(STEP_REPORT, PlanStepStatus.PENDING),
            )
    }
}

/** What the compound operation is asked to do. */
@Serializable
internal data class GraphRequest(
    /** The note the actions are read from. */
    val noteId: String,
)

/** What the first step found. */
@Serializable
internal data class GraphActions(
    /** The actions the note holds. Empty when it holds none. */
    val titles: List<String>,
)

/** What the operation produced. */
@Serializable
internal data class GraphOutcome(
    /** The proposal the actions were proposed in, or null when there was nothing to propose. */
    val proposalId: String?,
    /** How many actions were proposed. */
    val proposedCount: Int,
)

/** Where the actions of a note come from. Read-only: the port proposes nothing and writes nothing. */
internal interface GraphActionSource {
    /** The actions the note holds, in the order they were found. */
    suspend fun actions(noteId: String): List<String>
}

/** Where the proposals go. The port proposes; it never writes to the user's data. */
internal interface GraphProposalSink {
    /** Proposes the actions and answers the id of the proposal that holds them. */
    suspend fun propose(titles: List<String>): String
}
