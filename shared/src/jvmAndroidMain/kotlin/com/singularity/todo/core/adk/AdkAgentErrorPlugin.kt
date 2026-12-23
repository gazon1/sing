package com.singularity.todo.core.adk

import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.plugins.Plugin

/**
 * ADK plugin that routes agent errors to [AgentTurnDiagnostics].
 *
 * The plugin observes failures; it does not map, swallow, or replace them. The turn's
 * existing exception path remains the source of the caller-visible [LlmFailure].
 */
internal class AdkAgentErrorPlugin(private val diagnostics: AgentTurnDiagnostics) : Plugin {
    override val name: String = "singularity-agent-error-diagnostics"

    override suspend fun onAgentError(
        context: CallbackContext,
        error: Throwable,
    ) {
        diagnostics.noteAgentError(context, error)
    }
}
