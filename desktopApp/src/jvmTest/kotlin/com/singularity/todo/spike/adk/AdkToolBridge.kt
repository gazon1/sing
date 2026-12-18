package com.singularity.todo.spike.adk

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.singularity.todo.core.ai.AppTool
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * An [AppTool] seen by ADK as a [BaseTool].
 *
 * The tool is not re-implemented here: the name, the description, the schema of the arguments and
 * the execution all come from the app's own [AppTool]. The bridge only translates the shape.
 *
 * The failure handling is the app's own too — the wording and the bound of a failed tool call are
 * the ones `ToolCallLoop` produces, so a tool that fails in the ADK runtime fails the same way it
 * fails in the app's runtime, and the model is told the same thing about it.
 */
class AdkToolBridge(private val appTool: AppTool) : BaseTool(appTool.name, appTool.description) {
    override fun declaration(): FunctionDeclaration =
        FunctionDeclaration(
            name = appTool.name,
            description = appTool.description,
            parameters = AdkSchemaBridge.toAdkSchema(appTool.definition.parametersJsonSchema),
        )

    override suspend fun run(
        context: ToolContext,
        args: Map<String, Any?>,
    ): Any =
        try {
            mapOf(RESULT_KEY to appTool.execute(args.toJsonElement()))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (malformed: SerializationException) {
            mapOf(FunctionTool.ERROR_KEY to malformedArguments(malformed))
        } catch (malformed: IllegalArgumentException) {
            mapOf(FunctionTool.ERROR_KEY to malformedArguments(malformed))
        } catch (failure: Exception) {
            // Only the failures of the tool are the tool's own. A fatal error — a
            // VirtualMachineError, a ThreadDeath, a LinkageError — is the JVM saying that the
            // process is in trouble, and dressing it up as an ordinary tool failure would hide
            // it from the code that has to deal with it.
            mapOf(FunctionTool.ERROR_KEY to "The tool failed: ${failure.message ?: failure::class.simpleName}")
        }

    private fun malformedArguments(malformed: Throwable): String =
        "The arguments did not fit the tool \"${appTool.name}\" (${malformed.message}). " +
            "Check the argument names and the allowed values in the tool's description."
}

/**
 * The arguments the model sent, as the JSON the app's tools read.
 *
 * ADK hands the arguments over as a plain map; the app's tools take JSON. The values that reach
 * this function come from a model's function call, so they are JSON values already: a string, a
 * number, a boolean, a list, a map, or null.
 */
internal fun Map<String, Any?>.toJsonElement(): JsonElement =
    buildJsonObject {
        forEach { (name, value) -> put(name, value.toJsonValue()) }
    }

private fun Any?.toJsonValue(): JsonElement =
    when (this) {
        null -> JsonNull
        is String -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Int -> JsonPrimitive(this)
        is Long -> JsonPrimitive(this)
        is Double -> JsonPrimitive(this)
        is Float -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this.toDouble())
        is Map<*, *> -> buildJsonObject { forEach { (key, value) -> put(key.toString(), value.toJsonValue()) } }
        is Iterable<*> -> buildJsonArray { forEach { add(it.toJsonValue()) } }
        is JsonElement -> this
        else -> JsonPrimitive(toString())
    }
