package com.singularity.todo.core.ai

import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.observability.ToolCallContext
import com.singularity.todo.core.observability.ToolCallError
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import kotlinx.serialization.json.JsonElement

/**
 * A tool that records how it was used, and then behaves exactly like the tool it wraps.
 *
 * ## Why a decorator, and where it is not used
 *
 * The MCP server measures at its dispatch boundary instead: the registrar already owns
 * the call, the arguments and the outcome classification, and wrapping every tool there
 * would cost a second layer for the same fact. This decorator exists for the *in-app*
 * agent, where the only place that sees a tool call is the tool itself.
 *
 * ## What it must preserve
 *
 * The wrapper is transparent, and "transparent" has to be checked rather than assumed:
 *
 * * the **name and description** the agent reads — they come from the delegate;
 * * the **argument schema** the model reads — it comes from the delegate too;
 * * the **result**, which is the delegate's answer, unchanged.
 *
 * A wrapper that compiles but drops the definition would still "work" and would quietly
 * tell the agent something different about the tool — which is the failure this class of
 * defect produces.
 */
class RecordingTool(
    private val delegate: AppTool,
    private val recorder: ToolCallRecorder,
    private val source: ToolCallSource,
    private val context: () -> ToolCallContext = { ToolCallContext() },
    private val classify: (Throwable) -> ToolCallError? = { null },
) : AppTool {
    override val name: String get() = delegate.name

    override val description: String get() = delegate.description

    override val definition: ToolDefinition get() = delegate.definition

    override suspend fun execute(arguments: JsonElement): String =
        recorder.timed(
            tool = delegate.name,
            source = source,
            context = context(),
            classify = classify,
        ) {
            delegate.execute(arguments)
        }
}
