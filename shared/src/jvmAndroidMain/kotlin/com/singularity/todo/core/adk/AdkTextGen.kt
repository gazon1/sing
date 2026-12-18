package com.singularity.todo.core.adk

import co.touchlab.kermit.Logger
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.RecordingTool
import com.singularity.todo.core.ai.filterTools
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.TextGenPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.resolveModelWithFlags
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.util.UUID

/**
 * The app's own [TextGenPort], answered by a Google ADK agent.
 *
 * ## What is whose
 *
 * ADK owns the run: the loop over the model, the tool-call sequencing, the streaming of the
 * answer and the lifecycle of the turn, including its cancellation. The app owns everything the
 * run is made of: the tools, the catalogue they come from, the write policy, the kill switches,
 * the provider configuration and the transcript.
 *
 * The boundary is the app's [AgentEvent]s. ADK's events are translated into them by
 * [AdkEventBridge], and nothing of ADK's shape reaches a caller.
 *
 * ## The turn's end
 *
 * The run decides whether the turn finished: a run that ends normally completes the turn, and a
 * run that failed or was cancelled does not. A provider error is therefore not an event but the
 * absence of the completion event — the same contract the app's own runtime had.
 */
internal class AdkTextGen(
    private val models: ModelResolver,
    private val modelCatalog: ModelCatalogPort,
    private val provider: AdkProvider,
    private val settings: SettingsRepository,
    private val remoteConfigPort: RemoteConfigPort,
    allTools: List<AppTool>,
    toolCallRecorder: ToolCallRecorder? = null,
) : TextGenPort {
    /**
     * The tools the agent may call.
     *
     * Filtered on the current remote config flags: a tool whose flag is `false` is not offered to
     * the model at all. The flags are read at construction, so they are fixed for the lifetime of
     * the service instance (flags refresh is infrequent) — the same rule the app's own runtime
     * followed.
     */
    private val tools: List<AppTool> =
        run {
            val flags = remoteConfigPort.observe().value.mcpToolFlags
            filterTools(allTools, flags).also { enabled ->
                val disabled = allTools.map { it.name } - enabled.map { it.name }.toSet()
                if (disabled.isNotEmpty()) {
                    Logger.withTag("AdkTextGen").i { "Kill switch: disabled tools: $disabled" }
                }
            }
        }

    /**
     * The tools the agent may call, each wrapped so that its use is recorded.
     *
     * The wrapper is transparent — the model sees the same name, the same description and the
     * same arguments — so recording costs the model nothing and tells the report which tools the
     * in-app agent actually reaches for.
     */
    private val agentTools: List<AppTool> =
        tools.map { tool ->
            val recorder = toolCallRecorder ?: return@map tool
            RecordingTool(
                delegate = tool,
                recorder = recorder,
                source = ToolCallSource.IN_APP,
            )
        }

    override suspend fun generate(
        prompt: String,
        systemPrompt: String?,
        model: String?,
    ): Result<String> =
        runCatchingCancellable {
            val config = provider.config()
            if (config.apiKey.value.isBlank()) {
                return@runCatchingCancellable "(AI unavailable: API key not configured.)"
            }

            // An explicitly named model is still a model the remote config may have switched off:
            // the kill switch applies to every request, not only to the one the settings asked
            // for.
            val resolved =
                model?.let { requested ->
                    resolveModelWithFlags(requested, remoteConfigPort.observe().value.modelFlags)
                } ?: models.resolve()

            val effectiveSystemPrompt =
                systemPrompt
                    ?: settings.aiSystemPrompt.first().ifBlank { Prompts.chatSystem }

            val answer = StringBuilder()
            runTurn(
                message = prompt,
                systemPrompt = effectiveSystemPrompt,
                model = resolved,
                config = config,
            ).collect { event ->
                if (event is AgentEvent.TextDelta) answer.append(event.text)
            }
            answer.toString()
        }

    override fun streamChat(
        message: String,
        instructions: String,
    ): Flow<AgentEvent> =
        flow {
            val config = provider.config()
            if (config.apiKey.value.isBlank()) {
                // No completion event: the turn did not finish, it never started. A turn that ends
                // without one is a failed turn, and a failed turn says so — a completed turn whose
                // text mentions a missing key is a turn that reports two different things.
                emit(
                    AgentEvent.TextDelta("(AI unavailable: API key not configured. Set it in Settings > AI Provider.)"),
                )
                return@flow
            }

            val configuredPrompt = settings.aiSystemPrompt.first().ifBlank { Prompts.chatSystem }
            // The instructions are added to the persona, not swapped for it: the persona is who
            // the assistant is, and the instructions are what it is doing now.
            val systemPrompt = if (instructions.isBlank()) configuredPrompt else "$configuredPrompt\n\n$instructions"

            runTurn(
                message = message,
                systemPrompt = systemPrompt,
                model = models.resolve(),
                config = config,
            ).collect { emit(it) }
        }

    override suspend fun listModels(
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> = runCatchingCancellable { modelCatalog.list(baseUrl, apiKey) }

    /**
     * One turn of the agent: the model, the tools and the run.
     *
     * The agent is built per call, because what this call may do — the instructions — belongs to
     * the call and not to the agent. The provider configuration is resolved here too, so the key
     * of the profile that is active NOW is the key the request carries, and a switch of profile
     * cannot leave a key behind in a singleton.
     */
    @Suppress("TooGenericExceptionCaught") // the transport fails in more ways than one, and the turn names them all
    private fun runTurn(
        message: String,
        systemPrompt: String,
        model: ModelId,
        config: OpenAiConfig,
    ): Flow<AgentEvent> =
        flow {
            try {
                val agent =
                    LlmAgent(
                        name = AGENT_NAME,
                        model = provider.model(model, config),
                        instruction = Instruction(systemPrompt),
                        tools = agentTools.map { AdkToolBridge(it) },
                        maxSteps = MAX_ROUNDS + 1,
                        beforeModelCallbacks = listOf(RoundBound(MAX_ROUNDS)),
                    )

                val runner = InMemoryRunner(agent = agent, appName = APP_NAME)
                val bridge = AdkEventBridge()

                runner
                    .runAsync(
                        userId = USER_ID,
                        sessionId = UUID.randomUUID().toString(),
                        newMessage = Content.fromText(Role.USER, message),
                        runConfig =
                            RunConfig(
                                streamingMode = StreamingMode.SSE,
                                // The app's own bound, and not ADK's permissive default of 500.
                                maxLlmCalls = MAX_ROUNDS + 1,
                            ),
                    ).collect { event ->
                        if (event.errorCode != null || event.errorMessage != null) {
                            // A provider error is not an event of the turn: the turn failed, and
                            // the reader is told so by the absence of the completion event.
                            throw LlmFailure(
                                kind = LlmFailure.Kind.PROVIDER,
                                message = "The model endpoint refused the request.",
                            )
                        }
                        bridge.map(event).forEach { emit(it) }
                    }
            } catch (cancellation: CancellationException) {
                // A cancelled turn is not a failed turn: the reader cancelled it.
                throw cancellation
            } catch (failure: Exception) {
                // The transport's own failure, in the app's terms. The turn ends without the
                // completion event, which is what tells the reader that it did not finish.
                throw failure.toLlmFailure()
            }

            // The run finished: the turn finished. A run that was cancelled never gets here.
            emit(AgentEvent.TurnCompleted)
        }

    /**
     * The app's round bound, as ADK's own bound.
     *
     * The app allowed the model [MAX_ROUNDS] rounds of tool calls, and then one closing call that
     * had no tools and produced the answer. ADK counts model calls, so the closing call is the
     * [MAX_ROUNDS] + 1-st one, and it is the one that is sent without the tools: a model that
     * wants to keep calling tools at the bound is answered instead of being obeyed.
     */
    private class RoundBound(private val maxToolRounds: Int) : BeforeModelCallback {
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
    }

    private companion object {
        /** The name ADK knows the agent by. */
        const val AGENT_NAME = "singularity-todo"

        /** The name the run is made under. */
        const val APP_NAME = "singularity-todo"

        /** The user the run belongs to. The app has one user and many profiles. */
        const val USER_ID = "user"

        /**
         * How many rounds of tool calls the model may take.
         *
         * The app's own bound, unchanged: four rounds of tool calls, and a closing call that
         * answers. ADK's permissive default of 500 model calls is not the app's bound and is not
         * inherited.
         */
        const val MAX_ROUNDS = 4
    }
}
