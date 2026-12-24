package com.singularity.todo.core.adk

import co.touchlab.kermit.Logger
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.google.adk.kt.callbacks.AfterModelCallback
import com.google.adk.kt.callbacks.BeforeModelCallback
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.RecordingTool
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.LlmFailure
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.TextGenPort
import com.singularity.todo.core.llm.contract.AgentSession
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.resolveModelWithFlags
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.transform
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
 *
 * The class is the DI-built adapter of the ADK runtime: it holds the collaborators the turn
 * is made of, and each of them is one thing the turn cannot do without.
 */
@Suppress("LongParameterList")
internal class AdkTextGen(
    private val modelCatalog: ModelCatalogPort,
    private val provider: AdkProvider,
    private val settings: SettingsRepository,
    private val remoteConfigPort: RemoteConfigPort,
    private val sessions: AdkSessionService,
    allTools: List<AppTool>,
    toolCallRecorder: ToolCallRecorder? = null,
    private val conversationOwner: suspend () -> String = { AdkNames.USER },
    private val agentErrorSink: (AgentErrorDiagnostic) -> Unit = AgentTurnDiagnostics.defaultSink,
) : TextGenPort {
    /**
     * The tools the agent may call, each wrapped so that its use is recorded.
     *
     * The wrapper is transparent — the model sees the same name, the same description and the
     * same arguments — so recording costs the model nothing and tells the report which tools the
     * in-app agent actually reaches for.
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
            val resolved = resolveModel(config, model)

            val effectiveSystemPrompt =
                systemPrompt
                    ?: settings.aiSystemPrompt.first().ifBlank { Prompts.chatSystem }

            val answer = StringBuilder()
            runTurn(
                message = prompt,
                systemPrompt = effectiveSystemPrompt,
                model = resolved,
                config = config,
                session = null,
            ).collect { event ->
                if (event is AgentEvent.TextDelta) answer.append(event.text)
            }
            answer.toString()
        }

    override fun streamChat(
        message: String,
        instructions: String,
        session: AgentSession?,
    ): Flow<AgentEvent> =
        flow {
            val userId = if (session == null) AdkNames.USER else conversationOwner()
            val config = provider.config()
            if (session != null && userId != conversationOwner()) {
                throw CancellationException("The conversation's profile changed before the request started.")
            }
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
                model = resolveModel(config),
                config = config,
                session = session,
                userId = userId,
            ).collect { emit(it) }
        }

    override suspend fun listModels(
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> = runCatchingCancellable { modelCatalog.list(baseUrl, apiKey) }

    private fun resolveModel(
        config: OpenAiConfig,
        requested: String? = null,
    ): ModelId =
        resolveModelWithFlags(
            requested ?: config.defaultModelId,
            remoteConfigPort.observe().value.modelFlags,
            config.provider,
        )

    /**
     * One turn of the agent: the model, the tools and the run.
     *
     * The agent is built per call, because what this call may do — the instructions — belongs to
     * the call and not to the agent. The provider configuration is resolved here too, so the key
     * of the profile that is active NOW is the key the request carries, and a switch of profile
     * cannot leave a key behind in a singleton.
     *
     * The transport fails in more ways than one, and the turn names them all. The failure
     * that is caught does not travel on as itself: it becomes the app's LlmFailure, which
     * is the failure the caller of the turn is promised.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun runTurn(
        message: String,
        systemPrompt: String,
        model: ModelId,
        config: OpenAiConfig,
        session: AgentSession?,
        userId: String = AdkNames.USER,
    ): Flow<AgentEvent> =
        flow {
            // The retries the reader is told about. The channel is closed when the run is over,
            // so the flow of the retries ends with the run and not after it.
            val retries = Channel<AgentEvent>(Channel.UNLIMITED)
            val diagnostics = AgentTurnDiagnostics(providerId = config.provider.id, sink = agentErrorSink)
            try {
                val roundBound = RoundBound(MAX_ROUNDS)
                val agent =
                    buildAgent(
                        model = model,
                        systemPrompt = systemPrompt,
                        config = config,
                        retries = retries,
                        diagnostics = diagnostics,
                        roundBound = roundBound,
                    )

                val sessionId = session?.id ?: UUID.randomUUID().toString()
                val sessionKey = SessionKey(AdkNames.APP, userId, sessionId)
                // Unnamed turns have no conversation to return to. Their memory belongs to
                // this run and can be collected as soon as it ends, on every exit path.
                val runSessions = if (session == null) AdkSessionService() else sessions
                session?.let { runSessions.seed(sessionKey, it.history) }
                val runner =
                    InMemoryRunner(
                        agent = agent,
                        appName = AdkNames.APP,
                        // The conversation the turn belongs to: the runtime remembers it by name,
                        // and restores it from the app's transcript where its memory is empty.
                        sessionService = runSessions,
                        plugins = listOf(AdkAgentErrorPlugin(diagnostics)),
                    )
                val bridge = AdkEventBridge()

                logDisabledTools()

                val run =
                    runner.runAsync(
                        userId = userId,
                        sessionId = sessionId,
                        newMessage = Content.fromText(Role.USER, message),
                        runConfig =
                            RunConfig(
                                streamingMode = StreamingMode.SSE,
                                // The app's own bound, and not ADK's permissive default of 500.
                                maxLlmCalls = MAX_ROUNDS + 1,
                            ),
                    )

                // The run's events and the retries are one stream: a retry is reported while the
                // run waits for the answer, not after it.
                coroutineScope {
                    val turn = this
                    // The failure of the turn is held here instead of being thrown through the
                    // merge. Merging cancels the sibling the moment one of the sources fails,
                    // and the retry that was already reported would be lost with it: the reader
                    // would learn that the turn failed without ever learning that it was
                    // retried. The failure is thrown once the retries have been delivered.
                    var failure: Throwable? = null
                    val events: Flow<AgentEvent> =
                        merge(
                            run
                                .transform { event: com.google.adk.kt.events.Event ->
                                    if (event.errorCode != null || event.errorMessage != null) {
                                        // A provider error is not an event of the turn: the turn failed, and
                                        // the reader is told so by the absence of the completion event.
                                        throw LlmFailure(
                                            kind = LlmFailure.Kind.PROVIDER,
                                            message = "The model endpoint refused the request.",
                                        )
                                    }
                                    bridge.map(event).forEach { emit(it) }
                                }.onCompletion { cause ->
                                    retries.close()
                                    // merge collects each source in a child. Its cancelled child
                                    // would otherwise look like a normally completed turn.
                                    if (cause is CancellationException) turn.cancel(cause)
                                }.catch { cause ->
                                    // A cancelled turn is not a failed turn: the reader cancelled it,
                                    // and the cancellation travels on as itself.
                                    if (cause is CancellationException) throw cause
                                    failure = cause
                                },
                            retries.consumeAsFlow(),
                        )
                    events.collect { emit(it) }
                    failure?.let { throw it }
                }
            } catch (cancellation: CancellationException) {
                // A cancelled turn is not a failed turn: the reader cancelled it.
                throw cancellation
            } catch (failure: Exception) {
                // The transport's own failure, in the app's terms. The turn ends without the
                // completion event, which is what tells the reader that it did not finish.
                val mapped = failure.toLlmFailure()
                diagnostics.reportFailure(mapped)
                throw mapped
            } finally {
                retries.cancel()
            }

            // The run finished: the turn finished. A run that was cancelled never gets here.
            emit(AgentEvent.TurnCompleted)
        }

    /**
     * The agent of one turn: the model, the tools and the bound.
     *
     * The agent is built per turn, because what the turn may do belongs to the turn and not
     * to the agent: the tools are the tools of this call, and the model is the model of this
     * provider. The retries the transport reports are told to the reader through the channel
     * the turn owns.
     */
    private fun buildAgent(
        model: ModelId,
        systemPrompt: String,
        config: OpenAiConfig,
        retries: Channel<AgentEvent>,
        diagnostics: AgentTurnDiagnostics,
        roundBound: RoundBound,
    ): LlmAgent =
        LlmAgent(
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

    /**
     * The tools that are switched off, said once each.
     *
     * The switches are read per request, so the same tool would be reported on every request;
     * the log says it once, and the report is the log's — the reader is told by the tool not
     * being offered at all.
     */
    private fun logDisabledTools() {
        val disabled =
            allToolNames() -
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

    /** The names of every tool the app has. */
    private fun allToolNames(): Set<String> = toolSet.toolNames()

    /**
     * The app's round bound, as ADK's own bound.
     *
     * The app allowed the model [MAX_ROUNDS] rounds of tool calls, and then one closing call that
     * had no tools and produced the answer. ADK counts model calls, so the closing call is the
     * [MAX_ROUNDS] + 1-st one, and it is the one that is sent without the tools: a model that
     * wants to keep calling tools at the bound is answered instead of being obeyed.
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

    private companion object {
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
