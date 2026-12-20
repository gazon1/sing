package com.singularity.todo.core.adk

import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.filterTools

/**
 * The app's tools, as ADK's own catalogue.
 *
 * ## What ADK owns now
 *
 * The catalogue itself and the rights over it:
 *
 * - **which tools exist** — the toolset is what the agent is given, and what the model is
 *   shown;
 * - **which tools may be called right now** — a tool whose kill switch is off is not offered
 *   to the model at all, and a model that calls it anyway does not find it;
 * - **what a failed call looks like** — the wording of a failed call is ADK's
 *   [com.google.adk.kt.callbacks.OnToolErrorCallback]'s (see [AdkToolErrorHandler]).
 *
 * ## What the app still owns
 *
 * The tools themselves. Every tool is an [AppTool] of the app: its name, its description, the
 * schema of its arguments and its behaviour. The toolset translates them, and nothing else —
 * there is one catalogue in the app and one execution per tool, and ADK holds the handle to it.
 *
 * ## The rights are read per request
 *
 * The kill switches are read every time the tools are asked for, and ADK asks for them while it
 * builds the request. A switch that is turned off between two turns takes effect on the next
 * request, not on the next run of the app.
 */
internal class AdkToolSet(
    private val tools: List<AppTool>,
    /** The kill switches, read at the moment the tools are asked for. */
    private val flags: () -> Map<String, Boolean>,
) : Toolset {
    /** The names of every tool in the catalogue, switched on or not. */
    fun toolNames(): Set<String> = tools.map { it.name }.toSet()

    /** The tools the model may call right now. */
    override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> =
        filterTools(tools, flags()).map { tool: AppTool -> AdkToolBridge(tool) }

    /**
     * The request, with the declarations of the tools that may not be called removed.
     *
     * The tools of this toolset are the only ones ADK puts into the request, and they are put
     * there after this step — so in the ordinary case there is nothing to remove. The step is
     * here for the case where the agent carries other tools: a tool that is switched off must
     * not reach the model even when it came from somewhere else.
     */
    override suspend fun processLlmRequest(
        toolContext: ToolContext,
        llmRequest: LlmRequest,
    ): LlmRequest {
        val disabled = flags().filterValues { !it }.keys
        if (disabled.isEmpty()) return llmRequest
        val declarations = llmRequest.config.tools.orEmpty()
        val kept =
            declarations.mapNotNull { tool ->
                val declarations = tool.functionDeclarations ?: return@mapNotNull tool
                val keptDeclarations = declarations.filterNot { it.name in disabled }
                if (keptDeclarations.size == declarations.size) {
                    tool
                } else {
                    tool.copy(functionDeclarations = keptDeclarations)
                }
            }
        return llmRequest.copy(config = llmRequest.config.copy(tools = kept))
    }
}
