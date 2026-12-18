package com.singularity.todo.feature.ai

import co.touchlab.kermit.Logger
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.ai.RecordingTool
import com.singularity.todo.core.ai.ToolCallLoop
import com.singularity.todo.core.ai.filterTools
import com.singularity.todo.core.config.RemoteConfigPort
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.llm.AgentEvent
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.OpenAiConfig
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolDefinition
import com.singularity.todo.core.llm.resolveModelWithFlags
import com.singularity.todo.core.observability.ToolCallRecorder
import com.singularity.todo.core.observability.ToolCallSource
import com.singularity.todo.core.security.ProfileAwareSecureStorage
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.feature.ai.prompts.Prompts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/**
 * The in-app agent: the model, the tools, and the loop that ties them together.
 *
 * ## What it is made of
 *
 * Three app-owned pieces, and no framework between them:
 *
 * * a [CompletionPort] — how the model is asked;
 * * a [ModelResolver] — which model is asked;
 * * the tools, as [AppTool]s — what the model may do.
 *
 * The loop that runs them is [ToolCallLoop], and the transport that carries the request
 * is the app's own. Nothing here names a vendor.
 *
 * ## Kill switches
 *
 * Tools are filtered through [RemoteConfigPort.mcpToolFlags] at construction time; a tool
 * whose flag is `false` is not offered to the model at all. Models are resolved through
 * [RemoteConfigPort.modelFlags] — a disabled model falls back to the cheapest one that
 * answers.
 */
class AiAgentService(
    private val completionPort: CompletionPort,
    private val models: ModelResolver,
    private val modelCatalog: ModelCatalogPort,
    private val secureStorage: ProfileAwareSecureStorage,
    private val settings: SettingsRepository,
    allTools: List<AppTool>,
    private val remoteConfigPort: RemoteConfigPort,
    toolCallRecorder: ToolCallRecorder? = null,
) : TextGenPort {
    /**
     * The tools the agent may call.
     *
     * Filtered on the current remote config flags. Read at construction so this is fixed
     * for the lifetime of the service instance (flags refresh is infrequent).
     */
    private val tools: List<AppTool> =
        run {
            val flags = remoteConfigPort.observe().value.mcpToolFlags
            filterTools(allTools, flags).also { enabled ->
                val disabled = allTools.map { it.name } - enabled.map { it.name }.toSet()
                if (disabled.isNotEmpty()) {
                    Logger.withTag("AiAgentService").i { "Kill switch: disabled tools: $disabled" }
                }
            }
        }

    /**
     * The tools the agent may call, each wrapped so that its use is recorded.
     *
     * The wrapper is transparent — the model sees the same name, the same description
     * and the same arguments — so recording costs the model nothing and tells the report
     * which tools the in-app agent actually reaches for. The MCP server measures at its
     * own dispatch boundary instead; the two records share one event schema, so the
     * report reads both.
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

    private suspend fun requireApiKey(): String? =
        secureStorage.read(OpenAiConfig.KEY_OPENAI)?.takeIf { it.isNotBlank() }

    /**
     * Asks the model a question and answers with its text.
     *
     * The tools are offered here too: a question about the user's own data is answered
     * from the data, not from the model's imagination.
     */
    override suspend fun generate(
        prompt: String,
        systemPrompt: String?,
        model: String?,
    ): Result<String> =
        runCatchingCancellable {
            requireApiKey()
                ?: return@runCatchingCancellable "(AI unavailable: API key not configured.)"

            val effectiveSystemPrompt =
                systemPrompt
                    ?: settings.aiSystemPrompt.first().ifBlank { Prompts.chatSystem }
            // An explicitly named model is still a model the remote config may have switched
            // off: the kill switch applies to every request, not only to the one the settings
            // asked for. Otherwise a call that names a disabled model (the provider check in
            // Settings, for one) would talk to the model that was switched off.
            val resolved =
                model?.let { requested ->
                    resolveModelWithFlags(requested, remoteConfigPort.observe().value.modelFlags)
                } ?: models.resolve()

            val answer = StringBuilder()
            ToolCallLoop(tools = agentTools)
                .run(
                    initialMessages =
                        listOf(
                            ChatMessage.System(effectiveSystemPrompt),
                            ChatMessage.User(prompt),
                        ),
                    stream = { messages, definitions -> answered(messages, definitions, resolved) },
                ).collect { event ->
                    if (event is AgentEvent.TextDelta) answer.append(event.text)
                }
            answer.toString()
        }

    /**
     * Streams a chat response as it happens, letting the model call tools along the way.
     *
     * The model is offered the same tools the answer above is offered, and the same ones
     * the kill switch left standing. Without this, the chat screen answered questions
     * about the user's own data from the model's imagination, while the tools sat there
     * unused.
     *
     * The stream carries activity, not just text: the text as it arrives, the tool calls and
     * their outcomes, and the end of the turn. A reader can watch what the agent did.
     *
     * [instructions] is what this one call may do beyond the configured persona — the screen
     * format, for a call that may draw a screen. It is added to the persona, not swapped for
     * it: the persona is who the assistant is, and the instructions are what it is doing now.
     */
    override fun streamChat(
        message: String,
        instructions: String,
    ): Flow<AgentEvent> =
        flow {
            val apiKey = requireApiKey()
            if (apiKey == null) {
                // No completion event: the turn did not finish, it never started. A turn that ends
                // without one is a failed turn, and a failed turn says so — a completed turn whose
                // text mentions a missing key is a turn that reports two different things.
                emit(
                    AgentEvent.TextDelta("(AI unavailable: API key not configured. Set it in Settings > AI Provider.)"),
                )
                return@flow
            }

            val configuredPrompt = settings.aiSystemPrompt.first().ifBlank { Prompts.chatSystem }
            val systemPrompt = if (instructions.isBlank()) configuredPrompt else "$configuredPrompt\n\n$instructions"
            val model = models.resolve()

            ToolCallLoop(tools = agentTools)
                .run(
                    initialMessages =
                        listOf(
                            ChatMessage.System(systemPrompt),
                            ChatMessage.User(message),
                        ),
                    stream = { messages, definitions ->
                        completionPort.stream(messages, model, definitions)
                    },
                ).collect { event -> emit(event) }
        }

    override suspend fun listModels(
        baseUrl: String,
        apiKey: String,
    ): Result<List<String>> = runCatchingCancellable { modelCatalog.list(baseUrl, apiKey) }

    /**
     * One round of the model, answered in one piece.
     *
     * The loop is written around a stream, because that is what the chat screen reads; an
     * answer that is not streamed is the same round, delivered whole.
     */
    private fun answered(
        messages: List<ChatMessage>,
        definitions: List<ToolDefinition>,
        model: ModelId,
    ): Flow<ModelStreamFrame> =
        flow {
            val answer = completionPort.complete(messages, model, definitions)
            if (answer.text.isNotEmpty()) {
                emit(ModelStreamFrame.TextDelta(answer.text))
            }
            answer.toolCalls.forEach { call ->
                emit(ModelStreamFrame.ToolCallComplete(call.id, call.name, call.arguments.toString()))
            }
        }
}
