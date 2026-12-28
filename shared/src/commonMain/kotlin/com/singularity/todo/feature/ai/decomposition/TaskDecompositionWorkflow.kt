package com.singularity.todo.feature.ai.decomposition

import kotlinx.serialization.Serializable

/**
 * The compound operation the app runs as a workflow: break a task into sub-tasks and propose
 * them.
 *
 * ## What the operation is
 *
 * Two steps and a decision between them: ask the model for a plan, and -- when the plan names
 * something -- propose every sub-task of it in one proposal the user decides about. The steps
 * are ordered, and the second one depends on what the first one found, which is the shape a
 * graph owns (ADR `2026-12-23-typed-adk-graph-workflows.md`).
 *
 * ## What this type is
 *
 * The app's own contract with the runtime that carries the operation out. The request and the
 * outcome are the app's types on purpose: they cross the boundary of the runtime and nothing of
 * the runtime's shape crosses back.
 */
@Serializable
data class TaskDecompositionRequest(
    /** The task to break up. */
    val title: String,
    /** What the task says, when it says more than its title. */
    val description: String? = null,
    /** The priority the sub-tasks inherit, as the app reads it. */
    val priority: String = "Medium",
    /** The project the sub-tasks belong to, when the user named one. */
    val projectId: String? = null,
    /** The tags the sub-tasks inherit. */
    val tagIds: List<String> = emptyList(),
    /** The task the sub-tasks hang under, when there is one. */
    val parentTaskId: String? = null,
)

/**
 * What the operation produced.
 *
 * @property proposalCreated whether a proposal was stored. Nothing was created: the user
 *   decides about the sub-tasks in the proposal screen, and the task ids are the ids the
 *   tasks *will* have.
 * @property proposalId the proposal the user will find.
 * @property proposedTaskCount how many sub-tasks the proposal holds.
 * @property planSource where the plan came from.
 * @property error what went wrong, when something did.
 */
@Serializable
data class TaskDecompositionOutcome(
    val proposalCreated: Boolean = false,
    val proposalId: String = "",
    val proposedTaskCount: Int = 0,
    val planSource: TaskPlanSource = TaskPlanSource.EMPTY,
    val error: String? = null,
)

/**
 * Where the plan of a decomposition came from.
 *
 * The tool's own wire format names these "llm" and "empty"; this is the app's vocabulary, and
 * the tool is what speaks the wire format.
 */
@Serializable
enum class TaskPlanSource {
    /** The model answered with a plan. */
    MODEL,

    /** There was no plan: the model could not be reached, or it named no sub-tasks. */
    EMPTY,
}

/**
 * The compound operation, as the app's own contract.
 *
 * The implementation is the runtime's: the operation runs as a graph of typed nodes behind
 * `core/adk`, and this interface is the edge of that boundary. Nothing of the runtime's shape
 * is in it.
 */
interface TaskDecompositionWorkflow {
    /**
     * Breaks the task up and proposes the sub-tasks.
     *
     * The operation never applies anything: it proposes, and the user decides.
     */
    suspend fun decompose(request: TaskDecompositionRequest): TaskDecompositionOutcome
}
