package com.singularity.todo.core.ai

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * The JSON Schema of a tool's arguments, derived from the serializer that decodes them.
 *
 * ## The supported subset
 *
 * A tool's arguments are a data class, and this renders what a data class can hold:
 *
 * - `String`/`Char` → string, `Boolean` → boolean, `Int`/`Long`/`Short`/`Byte` → integer,
 *   `Float`/`Double` → number;
 * - an enum → a string with its values listed;
 * - a list or a set → an array with the schema of its items;
 * - a map → an object with the schema of its values as `additionalProperties`;
 * - a nested data class → an object with its own properties and required list;
 * - a nullable value → `anyOf` with `null`, so a client may send either.
 *
 * A property is required when the data class gives it no default value; a property
 * with a default is optional.
 *
 * ## What is not supported
 *
 * A polymorphic or open type (`Any`, a sealed hierarchy, a context-sensitive type)
 * has no honest schema, and a schema that silently pretends otherwise is worse than
 * no schema at all: the model would be told it may send anything, and the tool would
 * fail on what it was promised. Such a construct raises
 * [IllegalArgumentException] when the schema is built, naming the type that cannot
 * be rendered.
 */
object JsonSchema {
    /** The schema of [serializer]'s type, as the JSON text a model request carries. */
    fun of(serializer: KSerializer<*>): String = build(serializer.descriptor).toString()

    /** The schema of [descriptor]'s type, as a JSON object. */
    fun build(descriptor: SerialDescriptor): JsonObject {
        require(descriptor.kind == StructureKind.CLASS || descriptor.kind == StructureKind.OBJECT) {
            "A tool's arguments must be an object, but ${descriptor.serialName} is ${descriptor.kind}."
        }
        val properties = mutableMapOf<String, JsonElement>()
        val required = mutableListOf<String>()
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index)
            properties[name] = schemaOf(descriptor.getElementDescriptor(index))
            if (!descriptor.isElementOptional(index)) required.add(name)
        }
        return buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", JsonObject(properties))
            if (required.isNotEmpty()) {
                put("required", JsonArray(required.map { JsonPrimitive(it) }))
            }
        }
    }

    private fun schemaOf(descriptor: SerialDescriptor): JsonElement {
        val base = baseSchema(descriptor)
        if (!descriptor.isNullable) return base
        return buildJsonObject {
            put(
                "anyOf",
                buildJsonArray {
                    add(buildJsonObject { put("type", JsonPrimitive("null")) })
                    add(base)
                },
            )
        }
    }

    private fun baseSchema(descriptor: SerialDescriptor): JsonElement =
        when (descriptor.kind) {
            PrimitiveKind.STRING -> typed("string")

            PrimitiveKind.CHAR -> typed("string")

            PrimitiveKind.BOOLEAN -> typed("boolean")

            PrimitiveKind.BYTE,
            PrimitiveKind.SHORT,
            PrimitiveKind.INT,
            PrimitiveKind.LONG,
            -> typed("integer")

            PrimitiveKind.FLOAT,
            PrimitiveKind.DOUBLE,
            -> typed("number")

            SerialKind.ENUM -> enumSchema(descriptor)

            StructureKind.LIST,
            -> arraySchema(descriptor)

            StructureKind.MAP -> mapSchema(descriptor)

            StructureKind.CLASS,
            StructureKind.OBJECT,
            -> objectSchema(descriptor)

            // A polymorphic or contextual type has no honest schema: the model would be
            // told it may send anything, and the tool would fail on what it was promised.
            PolymorphicKind.OPEN,
            PolymorphicKind.SEALED,
            SerialKind.CONTEXTUAL,
            -> unsupported(descriptor)
        }

    private fun typed(type: String): JsonObject = buildJsonObject { put("type", JsonPrimitive(type)) }

    private fun enumSchema(descriptor: SerialDescriptor): JsonObject =
        buildJsonObject {
            put("type", JsonPrimitive("string"))
            put(
                "enum",
                buildJsonArray {
                    for (index in 0 until descriptor.elementsCount) {
                        add(JsonPrimitive(descriptor.getElementName(index)))
                    }
                },
            )
        }

    private fun arraySchema(descriptor: SerialDescriptor): JsonObject =
        buildJsonObject {
            put("type", JsonPrimitive("array"))
            put("items", schemaOf(descriptor.getElementDescriptor(0)))
        }

    private fun mapSchema(descriptor: SerialDescriptor): JsonObject =
        buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("additionalProperties", schemaOf(descriptor.getElementDescriptor(1)))
        }

    private fun objectSchema(descriptor: SerialDescriptor): JsonObject {
        val properties = mutableMapOf<String, JsonElement>()
        val required = mutableListOf<String>()
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index)
            properties[name] = schemaOf(descriptor.getElementDescriptor(index))
            if (!descriptor.isElementOptional(index)) required.add(name)
        }
        return buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", JsonObject(properties))
            if (required.isNotEmpty()) {
                put("required", JsonArray(required.map { JsonPrimitive(it) }))
            }
        }
    }

    private fun unsupported(descriptor: SerialDescriptor): Nothing =
        throw IllegalArgumentException(
            "${descriptor.serialName} (${descriptor.kind}) cannot be rendered as a tool schema. " +
                "A tool's arguments must be a data class of primitives, enums, lists, maps and nested data classes.",
        )
}
