package com.singularity.todo.core.adk

import co.touchlab.kermit.Logger
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.RecordingTool
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import kotlinx.coroutines.channels.Channel

/**
 * The agent of one chat turn.
 *
 * ## What is whose
 *
 * ADK owns the agent's shape: the model, the instruction, the tool catalogue and the
 * callbacks that bound the turn. The app owns the tools, the kill switches over them and the
 * provider the turn talks to.
 *
 * ## Why it is a class of its own
 *
 * The agent is built per turn -- what the turn may do belongs to the turn and not to the
 * agent -- and the building of it was the largest part of the chat adapter. Pulling it out
 * leaves the adapter with what only the adapter knows: the provider, the profile, the
 * transcript and the turn's own failure vocabulary. It also gives the workflow graphs a
 * sibling to sit next to: a graph that needs an agent builds one here too.
 */
internal class AdkChatAgent(
    private val provider: AdkProvider,
    private val remoteConfigPort: RemoteConfigPort,
    toolCallRecorder: ToolCallRecorder?,
    allTools: List<AppTool>,
) {
    /**
     * The tools the agent may call, each wrapped so that its use is recorded.
     *
     * The wrapper is transparent -- the model sees the same name, the same description and the
     * same arguments -- so recording costs the model nothing and tells the report which tools
     * the in-app agent actually reaches for.
     */
    private val toolSet: AdkToolSet =
        AdkToolSet(
            tools =
                allTools.map { tool ->
                    val recorder = toolCallRecorder ?: return@map tool
                    RecordingTool(
                        delegate = tool,
                        recorder = recorder,
                        source = ToolCallSource.IN_APP,
                    )
                },
            // The kill switches are read per request: a switch turned off between two turns
            // takes effect on the next request, not on the next run of the app.
            flags = { remoteConfigPort.observe().value.mcpToolFlags },
        )

    /** The tools the last request found switched off, so the log says it once. */
    private val reportedDisabled = mutableSetOf<String>()

    /**
     * Builds the agent of one turn.
     *
     * The agent is built per turn, because what the turn may do belongs to the turn and not
     * to the agent: the tools are the tools of this call, and the model is the model of this
     * provider. The retries the transport reports are told to the reader through the channel
     * the turn owns.
     */
    fun build(
        model: ModelId,
        systemPrompt: String,
        config: OpenAiConfig,
        retries: Channel<AgentEvent>,
        diagnostics: AgentTurnDiagnostics,
    ): LlmAgent {
        val roundBound = RoundBound(MAX_ROUNDS)
        return LlmAgent(
            name = AdkNames.AGENT,
            model =
                AdkRetryingModel(
                    name = model.model,
                    model = { onAttempt -> provider.model(model, config, onAttempt) },
                ) { attempt, total ->
                    // The transport says the attempt was retried: the diagnostics
                    // count the retries that really happened, not the calls.
                    diagnostics.noteRetry()
                    retries.trySend(AgentEvent.Retry(attempt, total))
                },
            instruction = Instruction(systemPrompt),
            // The catalogue and the rights over it are ADK's: a tool that is switched
            // off is not offered to the model at all.
            toolsets = listOf(toolSet),
            maxSteps = MAX_ROUNDS + 1,
            beforeModelCallbacks = listOf(roundBound),
            afterModelCallbacks = listOf(roundBound),
            // What a failed tool call looks like to the model is ADK's callback.
            onToolErrorCallbacks = listOf(AdkToolErrorHandler()),
        )
    }

    /**
     * The tools that are switched off, said once each.
     *
     * The switches are read per request, so the same tool would be reported on every request;
     * the log says it once, and the report is the log's -- the reader is told by the tool not
     * being offered at all.
     */
    fun logDisabledTools() {
        val disabled =
            toolSet.toolNames() -
                remoteConfigPort
                    .observe()
                    .value.mcpToolFlags
                    .filterValues { it }
                    .keys
        val fresh = disabled - reportedDisabled
        if (fresh.isNotEmpty()) {
            reportedDisabled.addAll(fresh)
            Logger.withTag("AdkTextGen").i { "Kill switch: disabled tools: $fresh" }
        }
    }

    /**
     * The app's round bound, as ADK's own bound.
     *
     * The app allowed the model [MAX_ROUNDS] rounds of tool calls, and then one closing call
     * that had no tools and produced the answer. ADK counts model calls, so the closing call
     * is the [MAX_ROUNDS] + 1-st one, and it is the one that is sent without the tools: a
     * model that wants to keep calling tools at the bound is answered instead of being obeyed.
     */
    private class RoundBound(private val maxToolRounds: Int) :
        BeforeModelCallback,
        AfterModelCallback {
        private var calls = 0

        override suspend fun call(
            context: CallbackContext,
            request: LlmRequest,
        ): CallbackChoice<LlmRequest, LlmResponse> {
            calls++
            return if (calls > maxToolRounds) {
                CallbackChoice.Continue(request.copy(config = request.config.copy(tools = emptyList())))
            } else {
                CallbackChoice.Continue(request)
            }
        }

        override suspend fun call(
            context: CallbackContext,
            response: LlmResponse,
        ): LlmResponse {
            // Removing the declarations does not remove ADK's execution catalogue. Reject a
            // function call in the closing response before ADK can dispatch another tool round.
            if (calls > maxToolRounds &&
                response.content
                    ?.parts
                    .orEmpty()
                    .any { it.functionCall != null }
            ) {
                throw LlmFailure(LlmFailure.Kind.PROVIDER, message = "The closing model response requested a tool.")
            }
            return response
        }
    }

    companion object {
        /**
         * How many rounds of tool calls the model may take.
         *
         * The app's own bound, unchanged: four rounds of tool calls, and a closing call that
         * answers. ADK's permissive default of 500 model calls is not the app's bound and is
         * not inherited.
         */
        const val MAX_ROUNDS = 4
    }
}
