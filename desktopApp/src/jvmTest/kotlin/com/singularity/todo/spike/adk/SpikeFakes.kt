package com.singularity.todo.spike.adk

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.Role
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolCall
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** One request the fake transport was asked to answer. */
data class SpikeModelRequest(val messages: List<ChatMessage>, val model: ModelId, val tools: List<ToolDefinition>)

/**
 * A transport that answers with a script.
 *
 * Each call to [stream] takes the next round of the script, so a turn that calls a tool and then
 * answers again is two rounds — the same shape the app's own loop has.
 */
class ScriptedCompletionPort(private val rounds: List<List<ModelStreamFrame>>) : CompletionPort {
    private var round = 0

    /** Every request the transport was asked, in order. */
    val requests: MutableList<SpikeModelRequest> = mutableListOf()

    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant {
        val frames = stream(messages, model, tools).toList()
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        frames.forEach { frame ->
            when (frame) {
                is ModelStreamFrame.TextDelta -> {
                    text.append(frame.text)
                }

                is ModelStreamFrame.ToolCallComplete -> {
                    calls +=
                        ToolCall(
                            id = frame.id.orEmpty(),
                            name = frame.name,
                            arguments = JsonObject(emptyMap()),
                        )
                }
            }
        }
        return ChatMessage.Assistant(text.toString(), calls)
    }

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> =
        flow {
            requests += SpikeModelRequest(messages, model, tools)
            val frames = rounds.getOrElse(round) { emptyList() }
            round++
            frames.forEach { emit(it) }
        }
}

/** A transport that never answers: the model call hangs until it is cancelled. */
class SilentCompletionPort : CompletionPort {
    override suspend fun complete(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): ChatMessage.Assistant = awaitCancellation()

    override fun stream(
        messages: List<ChatMessage>,
        model: ModelId,
        tools: List<ToolDefinition>,
    ): Flow<ModelStreamFrame> = flow { awaitCancellation() }
}

/**
 * A tool of the app's own shape, with the behaviour a test needs.
 *
 * It is an [AppTool] — the app's contract — so the bridge under test cannot tell it from a tool
 * the app really ships.
 */
class SpikeTool(
    override val name: String,
    override val description: String,
    private val answer: suspend (JsonElement) -> String,
) : AppTool {
    /** How often the tool was called. */
    var calls: Int = 0
        private set

    /** The arguments of every call, in order. */
    val arguments: MutableList<JsonElement> = mutableListOf()

    override val definition: ToolDefinition =
        ToolDefinition(
            name = name,
            description = description,
            parametersJsonSchema = """{"type":"object","properties":{"value":{"type":"string"}}}""",
        )

    override suspend fun execute(arguments: JsonElement): String {
        calls++
        this.arguments += arguments
        return answer(arguments)
    }
}

/** An ADK agent over the app's tools and a scripted transport. */
internal fun spikeAgent(
    tools: List<AppTool>,
    completion: CompletionPort,
    model: ModelId = ModelId(provider = "openai", model = "spike-model"),
    instructions: String = "",
): BaseAgent =
    LlmAgent(
        name = "spike",
        model = AdkModelBridge(name = model.model, completion = completion, resolveModel = { model }),
        tools = tools.map { AdkToolBridge(it) },
        staticInstruction = Content.fromText(Role.SYSTEM, instructions),
    )

/** The arguments of a tool call, as the JSON the app's tools read. */
internal fun spikeArguments(vararg pairs: Pair<String, String>): JsonObject =
    buildJsonObject {
        pairs.forEach { (name, value) -> put(name, JsonPrimitive(value)) }
    }
