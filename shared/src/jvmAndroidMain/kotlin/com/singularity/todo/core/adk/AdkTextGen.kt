package com.singularity.todo.core.adk

import com.google.adk.kt.agents.RunConfig
import com.google.adk.kt.agents.StreamingMode
import com.singularity.todo.core.ai.AppTool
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
    sessions: AdkSessionService,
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
    private val chatAgent: AdkChatAgent =
        AdkChatAgent(
            provider = provider,
            remoteConfigPort = remoteConfigPort,
            toolCallRecorder = toolCallRecorder,
            allTools = allTools,
        )

    /** The run: the runner, the session and the invocation, shared with the workflow graphs. */
    private val runAssembly: AdkRunAssembly = AdkRunAssembly(sessions)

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
                val agent =
                    chatAgent.build(
                        model = model,
                        systemPrompt = systemPrompt,
                        config = config,
                        retries = retries,
                        diagnostics = diagnostics,
                    )

                val bridge = AdkEventBridge()

                chatAgent.logDisabledTools()

                // The run: the runner, the session and the invocation. The conversation the
                // turn belongs to is named, and the runtime restores it from the app's
                // transcript where its memory is empty; an unnamed turn's memory is its own.
                val run =
                    runAssembly.runAgent(
                        agent = agent,
                        request =
                            AdkRunRequest(
                                userId = userId,
                                session = session,
                                message = message,
                                runConfig =
                                    RunConfig(
                                        streamingMode = StreamingMode.SSE,
                                        // The app's own bound, and not ADK's permissive default of 500.
                                        maxLlmCalls = AdkChatAgent.MAX_ROUNDS + 1,
                                    ),
                            ),
                        plugins = listOf(AdkAgentErrorPlugin(diagnostics)),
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
}
