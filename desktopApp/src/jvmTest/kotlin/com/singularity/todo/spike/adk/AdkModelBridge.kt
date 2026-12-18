package com.singularity.todo.spike.adk

import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.singularity.todo.core.llm.contract.ChatMessage
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.llm.contract.ModelId
import com.singularity.todo.core.llm.contract.ModelStreamFrame
import com.singularity.todo.core.llm.contract.ToolCall
import com.singularity.todo.core.llm.contract.ToolDefinition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The app's own model transport, seen by ADK as a [Model].
 *
 * ADK asks a model for content; the app asks an OpenAI-compatible endpoint for content, through
 * its own [CompletionPort]. This bridge is the seam between the two, and it is deliberately thin:
 * the provider, the base URL, the model and the credentials stay where the app keeps them — in the
 * settings and in the secure storage — and the request ADK builds is translated into the app's own
 * request shape.
 *
 * Nothing here knows about Gemini, Vertex or the GenAI SDK. That is the point of the spike: ADK's
 * only bundled model integration is a Google one, and the app's providers are not Google's.
 */
class AdkModelBridge(
    override val name: String,
    private val completion: CompletionPort,
    private val resolveModel: suspend () -> ModelId,
) : Model {
    override fun generateContent(
        request: LlmRequest,
        stream: Boolean,
    ): Flow<LlmResponse> =
        flow {
            val messages = request.toChatMessages()
            val tools = request.toToolDefinitions()
            val model = resolveModel()

            val text = StringBuilder()
            val calls = mutableListOf<Part>()

            completion.stream(messages, model, tools).collect { frame ->
                when (frame) {
                    is ModelStreamFrame.TextDelta -> {
                        text.append(frame.text)
                        if (stream) {
                            emit(
                                LlmResponse(
                                    content = Content(role = Role.MODEL, parts = listOf(Part(text = frame.text))),
                                    partial = true,
                                ),
                            )
                        }
                    }

                    is ModelStreamFrame.ToolCallComplete -> {
                        calls += Part(functionCall = frame.toFunctionCall())
                    }
                }
            }

            // The closing response carries the whole text of the turn and the tool calls.
            //
            // ADK does not aggregate a streamed answer: it stores in the session only the events
            // that are not partial, so the text of a streamed turn would be lost from the
            // conversation unless the closing response repeats it. The app's contract counts text
            // as an addition, so the event bridge reads the closing text as the end of the
            // already-delivered deltas, and not as new text.
            val closingParts =
                buildList {
                    if (text.isNotEmpty()) add(Part(text = text.toString()))
                    addAll(calls)
                }
            emit(LlmResponse(content = Content(role = Role.MODEL, parts = closingParts), partial = false))
        }
}

/** The ADK request, as the app's own conversation. */
internal fun LlmRequest.toChatMessages(): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    config.systemInstruction?.let { instruction ->
        val text = instruction.parts.mapNotNull { it.text }.joinToString("\n")
        if (text.isNotBlank()) messages += ChatMessage.System(text)
    }
    for (content in contents) {
        val toolResults =
            content.parts.mapNotNull { it.functionResponse }.map { response ->
                ChatMessage.ToolResult(
                    callId = response.id.orEmpty(),
                    toolName = response.name,
                    content = response.response.toText(),
                    isError = response.response.containsKey("error"),
                )
            }
        if (toolResults.isNotEmpty()) {
            messages += toolResults
            continue
        }
        val text = content.parts.mapNotNull { it.text }.joinToString("\n")
        val calls =
            content.parts.mapNotNull { it.functionCall }.map { call ->
                ToolCall(id = call.id.orEmpty(), name = call.name, arguments = call.args.toJsonElement())
            }
        when {
            calls.isNotEmpty() -> messages += ChatMessage.Assistant(text = text, toolCalls = calls)
            content.role == Role.MODEL -> messages += ChatMessage.Assistant(text = text)
            else -> messages += ChatMessage.User(text)
        }
    }
    return messages
}

/** The tools ADK offers, as the app's own tool definitions. */
internal fun LlmRequest.toToolDefinitions(): List<ToolDefinition> =
    config.tools
        .orEmpty()
        .flatMap { it.functionDeclarations.orEmpty() }
        .map { declaration ->
            ToolDefinition(
                name = declaration.name,
                description = declaration.description,
                parametersJsonSchema =
                    declaration.parameters?.let { AdkSchemaBridge.toJsonSchema(it) } ?: EMPTY_SCHEMA,
            )
        }

private const val EMPTY_SCHEMA = "{\"type\":\"object\",\"properties\":{}}"

/** The tool call the app's transport reported, as ADK's function call. */
private fun ModelStreamFrame.ToolCallComplete.toFunctionCall(): FunctionCall {
    val parsed =
        runCatching { Json.parseToJsonElement(arguments) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())
    return FunctionCall(name = name, args = parsed.toPlainMap(), id = id)
}

/** The arguments of a function call, as the plain values ADK hands to a tool. */
private fun JsonObject.toPlainMap(): Map<String, Any?> = mapValues { (_, value) -> value.toPlainValue() }

private fun JsonElement.toPlainValue(): Any? =
    when (this) {
        is JsonPrimitive -> {
            when {
                isString -> content

                // A number keeps its kind: an integer that arrives as `7.0` cannot be decoded
                // into an `Int` by the app's own tools.
                else -> content.toLongOrNull() ?: content.toDoubleOrNull() ?: content
            }
        }

        is JsonObject -> {
            mapValues { (_, value) -> value.toPlainValue() }
        }

        is JsonArray -> {
            map { it.toPlainValue() }
        }

        is JsonNull -> {
            "null"
        }
    }

/** The response of a tool, as the text the model reads. */
private fun Map<String, Any?>.toText(): String = entries.joinToString("\n") { (key, value) -> "$key: ${value ?: ""}" }
