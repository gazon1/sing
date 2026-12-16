package com.singularity.todo.mcp.schema

import com.singularity.todo.core.llm.contract.ToolDefinition
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Turns an app-owned tool definition into an MCP [ToolSchema].
 *
 * The definition already carries the JSON Schema of the tool's arguments — it is derived
 * from the same serializer that decodes them — so the schema the client reads and the
 * arguments the tool accepts cannot drift apart.
 *
 * NOTE: [ToolSchema.schema] is deliberately left null — the SDK sample
 * (samples/weather-stdio-server) does not populate it, and the MCP spec treats
 * `schema` as the JSON Schema 2020-12 dialect URI. If we embedded the schema JSON
 * as the value (the previous implementation), MCP clients like Fred Perry's Todo
 * List interpreted it as a dialect URI and rejected the tool with:
 *   "JSON Schema declares an unsupported dialect"
 */
object AppToolSchema {
    /** The parsed argument schema of [definition], or an empty object if it cannot be read. */
    fun parameters(definition: ToolDefinition): JsonObject =
        runCatching {
            kotlinx.serialization.json.Json
                .parseToJsonElement(definition.parametersJsonSchema) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap())

    /** The names of the arguments the tool requires. */
    fun requiredParameters(definition: ToolDefinition): List<String> =
        (parameters(definition)["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            .orEmpty()

    /** The names of the arguments the tool accepts but does not require. */
    fun optionalParameters(definition: ToolDefinition): List<String> {
        val properties = parameters(definition)["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = requiredParameters(definition).toSet()
        return properties.keys.filterNot { it in required }
    }

    /** The MCP schema of the tool's arguments. */
    fun build(definition: ToolDefinition): ToolSchema {
        val schema = parameters(definition)
        val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = requiredParameters(definition)
        return ToolSchema(
            schema = null as String?,
            properties = properties,
            required = required.takeIf { it.isNotEmpty() },
            defs = null as JsonObject?,
        )
    }

    /** The property schemas of [definition], for a caller that wants them one by one. */
    fun properties(definition: ToolDefinition): Map<String, JsonElement> =
        (parameters(definition)["properties"] as? JsonObject)?.toMap().orEmpty()
}
