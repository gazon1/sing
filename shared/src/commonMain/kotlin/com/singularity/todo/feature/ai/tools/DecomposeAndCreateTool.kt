package com.singularity.todo.feature.ai.tools

import com.singularity.todo.core.ai.JsonTool
import com.singularity.todo.core.ai.ToolOutputJson
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionRequest
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionWorkflow
import com.singularity.todo.feature.ai.decomposition.TaskPlanSource
import kotlinx.serialization.Serializable

/**
 * The tool the model reaches for to break a task up.
 *
 * ## What the tool is now
 *
 * The tool is the edge of the operation, not the operation. The compound operation -- ask the
 * model for a plan, propose every sub-task of it, and say nothing when there is no plan -- runs
 * as a graph of typed nodes behind `core/adk`, and this tool asks it to run and reports what
 * it produced.
 *
 * Why it is a separate tool:
 * - [DecomposeTaskTool] is intentionally plan-only (returns a JSON list and exits);
 *   callers have to repeat the orchestration of [CreateTaskTool] per sub-task.
 *   That pattern failed at least once in dogfooding when the LLM was down and the
 *   caller had to remember to fall back to a hand-rolled list.
 * - [DecomposeAndCreateTool] consolidates the workflow: one call, one proposal
 *   holding every sub-task. The operation itself handles the "no LLM available"
 *   fallback by proposing nothing, so callers can detect that case from the
 *   response and provide a manual fallback at the agent level.
 *
 * Input fields mirror [CreateTaskTool] so the proposed sub-tasks inherit the same
 * project / tag / priority context as the parent.
 *
 * ## Why it proposes and does not write
 *
 * A decomposition is the model's reading of a task, and a reading the user never
 * saw is not something to write into their list. So the sub-tasks are proposed,
 * the way a single created task is proposed, and the user decides about all of
 * them at once.
 */
@Serializable
data class DecomposeAndCreateInput(
    val title: String,
    val description: String? = null,
    val priority: String = "Medium",
    val projectId: String? = null,
    val tagIds: List<String> = emptyList(),
    val parentTaskId: String? = null,
)

/**
 * What came of the request.
 *
 * @property proposedTaskCount how many tasks the proposal holds. Nothing was
 *   created, so there are no task ids to report: an id naming a task that does
 *   not exist would be a fact the model could not check.
 */
@Serializable
data class DecomposeAndCreateOutput(
    val proposalCreated: Boolean,
    val proposalId: String,
    val proposedTaskCount: Int,
    val planSource: String, // "llm" | "empty"
    val error: String? = null,
)

class DecomposeAndCreateTool(private val decomposition: TaskDecompositionWorkflow) :
    JsonTool<DecomposeAndCreateInput>(DecomposeAndCreateInput.serializer(), NAME, DESCRIPTION) {
    override suspend fun execute(args: DecomposeAndCreateInput): String {
        val outcome =
            decomposition.decompose(
                TaskDecompositionRequest(
                    title = args.title,
                    description = args.description,
                    priority = args.priority,
                    projectId = args.projectId,
                    tagIds = args.tagIds,
                    parentTaskId = args.parentTaskId,
                ),
            )

        return ToolOutputJson.encodeToString(
            DecomposeAndCreateOutput.serializer(),
            DecomposeAndCreateOutput(
                proposalCreated = outcome.proposalCreated,
                proposalId = outcome.proposalId,
                proposedTaskCount = outcome.proposedTaskCount,
                planSource = outcome.planSource.wireName,
                error = outcome.error,
            ),
        )
    }

    companion object {
        const val NAME = "decompose_and_create"
        const val DESCRIPTION =
            "Asks the LLM to break a task into sub-tasks, then proposes each sub-task in one call. " +
                "The sub-tasks are proposed, not created — the user sees them and decides. " +
                "planSource='llm' or 'empty' (LLM unavailable)."
    }
}

/**
 * The name the tool's own wire format uses for a source of a plan.
 *
 * The vocabulary of the wire is "llm" and "empty"; the app's own is
 * [TaskPlanSource.MODEL] and [TaskPlanSource.EMPTY]. The mapping lives here, so the two cannot
 * drift apart.
 */
private val TaskPlanSource.wireName: String
    get() =
        when (this) {
            TaskPlanSource.MODEL -> "llm"
            TaskPlanSource.EMPTY -> "empty"
        }
