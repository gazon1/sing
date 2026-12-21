package com.singularity.todo.core.adk

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.singularity.todo.core.ai.AppTool
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * An [AppTool] seen by ADK as a [BaseTool].
 *
 * The tool is not re-implemented here: the name, the description, the schema of the arguments and
 * the execution all come from the app's own [AppTool]. The bridge only translates the shape, so
 * the app keeps one catalogue and one implementation per tool.
 *
 * The failure handling is ADK's: a tool that fails throws, and ADK asks
 * [AdkToolErrorHandler] what to tell the model. The wording is the app's own — the same words the
 * app's own runtime produced — so a tool that fails under ADK fails the way it failed before, and
 * the model is told the same thing about it.
 */
internal class AdkToolBridge(private val appTool: AppTool) : BaseTool(appTool.name, appTool.description) {
    override fun declaration(): FunctionDeclaration =
        FunctionDeclaration(
            name = appTool.name,
            description = appTool.description,
            parameters = AdkSchemaBridge.toAdkSchema(appTool.definition.parametersJsonSchema),
        )

    override suspend fun run(
        context: ToolContext,
        args: Map<String, Any?>,
    ): Any = mapOf(BaseTool.RESULT_KEY to appTool.execute(args.toJsonElement()))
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

        // ADK 2.1.0 decodes untyped numbers through Gson as Double, even JSON integers.
        is Double -> toJsonNumber()

        is Number -> JsonPrimitive(this)

        is Map<*, *> -> buildJsonObject { forEach { (key, value) -> put(key.toString(), value.toJsonValue()) } }

        is Iterable<*> -> buildJsonArray { forEach { add(it.toJsonValue()) } }

        is JsonElement -> this

        else -> JsonPrimitive(toString())
    }

/** Restore integral values only in the range where Double preserves distinct integer values. */
private fun Double.toJsonNumber(): JsonPrimitive {
    val integer = toLong()
    return if (integer in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER && integer.toDouble() == this) {
        JsonPrimitive(integer)
    } else {
        JsonPrimitive(this)
    }
}

private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
