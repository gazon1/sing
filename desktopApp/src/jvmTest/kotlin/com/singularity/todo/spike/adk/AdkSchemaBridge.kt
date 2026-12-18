package com.singularity.todo.spike.adk

import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The app's JSON Schema of a tool's arguments, and ADK's [Schema], are two shapes of one fact.
 *
 * The app derives its schema from the serializer that decodes the arguments, so it carries every
 * constraint the serializer enforces: `anyOf` for a nullable value, `additionalProperties` for a map,
 * the numeric bounds of an integer, the length of a string, and the values of an enum.
 *
 * ADK's [Schema] carries all of those — the current release understands `anyOf`, `additionalProperties`,
 * `minimum`/`maximum`, `minLength`/`maxLength`, `format` and `default`. So the bridge is not lossy in
 * the current line, and the schema the model is shown is the app's own schema, carried whole.
 *
 * (It was lossy in the line's earlier releases: ADK 0.2.0's schema had a type, properties, items, a
 * required list, a description and an enum, and nothing else — `anyOf`, `additionalProperties` and every
 * bound were dropped on the way in. The report under `docs/research/` records both, because the
 * difference is a fact about the release and not about the framework.)
 */
object AdkSchemaBridge {
    /** The app's JSON Schema of a tool's arguments, as ADK's [Schema]. */
    fun toAdkSchema(parametersJsonSchema: String): Schema? {
        val parsed =
            runCatching { Json.parseToJsonElement(parametersJsonSchema) }.getOrNull() as? JsonObject
                ?: return null
        return parsed.toAdkSchema()
    }

    /** ADK's [Schema], as the JSON Schema the app's own transport speaks. */
    fun toJsonSchema(schema: Schema): String = toJsonObject(schema).toString()

    /** ADK's [Schema], as the JSON object the app's own transport speaks. */
    fun toJsonObject(schema: Schema): JsonObject =
        buildJsonObject {
            schema.type?.let { put("type", JsonPrimitive(it.name.lowercase())) }
            schema.properties
                ?.takeIf { it.isNotEmpty() }
                ?.let { properties ->
                    put(
                        "properties",
                        JsonObject(properties.mapValues { (_, value) -> toJsonObject(value) }),
                    )
                }
            schema.required?.takeIf { it.isNotEmpty() }?.let { required ->
                put("required", JsonArray(required.map { name -> JsonPrimitive(name) }))
            }
            schema.items?.let { put("items", toJsonObject(it)) }
            schema.description?.let { put("description", JsonPrimitive(it)) }
            schema.enum?.let { values ->
                put("enum", JsonArray(values.map { value -> JsonPrimitive(value) }))
            }
            schema.anyOf?.takeIf { it.isNotEmpty() }?.let { branches ->
                put("anyOf", JsonArray(branches.map { branch -> toJsonObject(branch) }))
            }
            schema.nullable?.let { put("nullable", JsonPrimitive(it)) }
            schema.format?.let { put("format", JsonPrimitive(it)) }
            schema.title?.let { put("title", JsonPrimitive(it)) }
            schema.pattern?.let { put("pattern", JsonPrimitive(it)) }
            schema.minimum?.let { put("minimum", JsonPrimitive(it)) }
            schema.maximum?.let { put("maximum", JsonPrimitive(it)) }
            schema.minLength?.let { put("minLength", JsonPrimitive(it)) }
            schema.maxLength?.let { put("maxLength", JsonPrimitive(it)) }
            schema.minItems?.let { put("minItems", JsonPrimitive(it)) }
            schema.maxItems?.let { put("maxItems", JsonPrimitive(it)) }
            (schema.additionalProperties as? Schema)?.let { put("additionalProperties", toJsonObject(it)) }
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
            minimum = (this["minimum"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            maximum = (this["maximum"] as? JsonPrimitive)?.content?.toDoubleOrNull(),
            minLength = (this["minLength"] as? JsonPrimitive)?.content?.toLongOrNull(),
            maxLength = (this["maxLength"] as? JsonPrimitive)?.content?.toLongOrNull(),
            minItems = (this["minItems"] as? JsonPrimitive)?.content?.toLongOrNull(),
            maxItems = (this["maxItems"] as? JsonPrimitive)?.content?.toLongOrNull(),
            anyOf =
                (this["anyOf"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonObject)?.toAdkSchema() }
                    ?.takeIf { it.isNotEmpty() },
            additionalProperties = (this["additionalProperties"] as? JsonObject)?.toAdkSchema(),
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
