package com.singularity.todo.core.adk

import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The app's JSON Schema of a tool's arguments, and ADK's [Schema], are two shapes of one fact.
 *
 * The app derives its schema from the serializer that decodes the arguments, so it carries every
 * constraint the serializer enforces: `anyOf` for a nullable value, `additionalProperties` for a
 * map, the numeric bounds of an integer, the length of a string, and the values of an enum.
 *
 * ADK's [Schema] carries all of those — the 2.1.0 line understands `anyOf`,
 * `additionalProperties`, `minimum`/`maximum`, `minLength`/`maxLength`, `format` and `default`.
 * ADK's 2.1.0 Chat Completions renderer omits `additionalProperties`, even when present in
 * [Schema]. The application decoder still enforces its argument types.
 */
internal object AdkSchemaBridge {
    /** The app's JSON Schema of a tool's arguments, as ADK's [Schema]. */
    fun toAdkSchema(parametersJsonSchema: String): Schema? {
        val parsed =
            runCatching { Json.parseToJsonElement(parametersJsonSchema) }.getOrNull() as? JsonObject
                ?: return null
        return parsed.toAdkSchema()
    }

    private fun JsonObject.toAdkSchema(): Schema =
        Schema(
            type = typeName()?.let { typeOf(it) },
            properties =
                (this["properties"] as? JsonObject)
                    ?.mapNotNull { (name, value) ->
                        val property = value as? JsonObject ?: return@mapNotNull null
                        name to property.toAdkSchema()
                    }?.toMap()
                    ?.takeIf { it.isNotEmpty() },
            items = (this["items"] as? JsonObject)?.toAdkSchema(),
            required =
                (this["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?.takeIf { it.isNotEmpty() },
            description = (this["description"] as? JsonPrimitive)?.content,
            enum =
                (this["enum"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
                    ?.takeIf { it.isNotEmpty() },
            format = (this["format"] as? JsonPrimitive)?.content,
            title = (this["title"] as? JsonPrimitive)?.content,
            pattern = (this["pattern"] as? JsonPrimitive)?.content,
            nullable = (this["nullable"] as? JsonPrimitive)?.booleanOrNull,
            default = this["default"],
            minimum = (this["minimum"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            maximum = (this["maximum"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            minLength = (this["minLength"] as? JsonPrimitive)?.content?.toLongOrNull(),
            maxLength = (this["maxLength"] as? JsonPrimitive)?.content?.toLongOrNull(),
            minItems = (this["minItems"] as? JsonPrimitive)?.content?.toLongOrNull(),
            maxItems = (this["maxItems"] as? JsonPrimitive)?.content?.toLongOrNull(),
            minProperties = (this["minProperties"] as? JsonPrimitive)?.content?.toLongOrNull(),
            maxProperties = (this["maxProperties"] as? JsonPrimitive)?.content?.toLongOrNull(),
            anyOf =
                (this["anyOf"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.toAdkSchema() }
                    ?.takeIf { it.isNotEmpty() },
            additionalProperties =
                when (val additional = this["additionalProperties"]) {
                    is JsonObject -> additional.toAdkSchema()
                    is JsonPrimitive -> additional.booleanOrNull
                    is JsonArray, null -> null
                },
        )

    private fun JsonObject.typeName(): String? = (this["type"] as? JsonPrimitive)?.content

    private fun typeOf(name: String): Type? =
        when (name) {
            "string" -> Type.STRING
            "number" -> Type.NUMBER
            "integer" -> Type.INTEGER
            "boolean" -> Type.BOOLEAN
            "array" -> Type.ARRAY
            "object" -> Type.OBJECT
            "null" -> Type.NULL
            else -> null
        }
}
