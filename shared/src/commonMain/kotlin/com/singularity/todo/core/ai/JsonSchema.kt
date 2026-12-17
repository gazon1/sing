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
 * - `String` → string, `Char` → a string of exactly one character, `Boolean` → boolean,
 *   `Byte`/`Short`/`Int`/`Long` → an integer within the range of the type,
 *   `Float`/`Double` → number;
 * - an enum → a string with its values listed;
 * - a list or a set → an array with the schema of its items;
 * - a map → an object with the schema of its values as `additionalProperties`, as long as
 *   the key is one a JSON object can hold (see below);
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
 *
 * The same holds for a map whose key a JSON object cannot hold: the arguments are read
 * with a reader that does not allow structured map keys, so a key that is not a
 * primitive or an enum is refused when the schema is built, not when the tool is
 * called.
 *
 * Every bound the schema names is the one the serializer itself enforces, so a schema
 * and the decoder that reads the arguments cannot disagree about what a call may
 * carry.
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
            PrimitiveKind.STRING -> {
                typed("string")
            }

            PrimitiveKind.CHAR -> {
                typed(
                    "string",
                    "minLength" to JsonPrimitive(1),
                    "maxLength" to JsonPrimitive(1),
                )
            }

            PrimitiveKind.BOOLEAN -> {
                typed("boolean")
            }

            PrimitiveKind.BYTE -> {
                typed(
                    "integer",
                    "minimum" to JsonPrimitive(Byte.MIN_VALUE.toLong()),
                    "maximum" to JsonPrimitive(Byte.MAX_VALUE.toLong()),
                )
            }

            PrimitiveKind.SHORT -> {
                typed(
                    "integer",
                    "minimum" to JsonPrimitive(Short.MIN_VALUE.toLong()),
                    "maximum" to JsonPrimitive(Short.MAX_VALUE.toLong()),
                )
            }

            PrimitiveKind.INT -> {
                typed(
                    "integer",
                    "minimum" to JsonPrimitive(Int.MIN_VALUE.toLong()),
                    "maximum" to JsonPrimitive(Int.MAX_VALUE.toLong()),
                )
            }

            PrimitiveKind.LONG -> {
                typed(
                    "integer",
                    "minimum" to JsonPrimitive(Long.MIN_VALUE),
                    "maximum" to JsonPrimitive(Long.MAX_VALUE),
                )
            }

            PrimitiveKind.FLOAT,
            PrimitiveKind.DOUBLE,
            -> {
                typed("number")
            }

            SerialKind.ENUM -> {
                enumSchema(descriptor)
            }

            StructureKind.LIST,
            -> {
                arraySchema(descriptor)
            }

            StructureKind.MAP -> {
                mapSchema(descriptor)
            }

            StructureKind.CLASS,
            StructureKind.OBJECT,
            -> {
                objectSchema(descriptor)
            }

            // A polymorphic or contextual type has no honest schema: the model would be
            // told it may send anything, and the tool would fail on what it was promised.
            PolymorphicKind.OPEN,
            PolymorphicKind.SEALED,
            SerialKind.CONTEXTUAL,
            -> {
                unsupported(descriptor)
            }
        }

    /**
     * A typed schema, with the constraints that the type carries.
     *
     * The constraints are the ones the serializer itself enforces: a value outside them
     * is refused when the arguments are decoded, so a schema that did not name them
     * would promise the model a call the tool cannot accept. A numeric bound is written
     * as a long, so the range of [Long] keeps its last digit instead of being rounded
     * through a double.
     */
    private fun typed(
        type: String,
        vararg constraints: Pair<String, JsonElement>,
    ): JsonObject =
        buildJsonObject {
            put("type", JsonPrimitive(type))
            constraints.forEach { (name, value) -> put(name, value) }
        }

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

    /**
     * The schema of a map: a JSON object whose values have the schema of the map's values.
     *
     * The key is checked first, because the object shape promises the model that the
     * arguments arrive as a JSON object, and the reader that decodes them can only read
     * such an object when the key is one a JSON object key can be: a primitive or an enum,
     * and not nullable. A structured key would need a reader configured with
     * `allowStructuredMapKeys`, and a nullable key would be written as a bare `null`,
     * which is not JSON at all.
     */
    private fun mapSchema(descriptor: SerialDescriptor): JsonObject {
        val key = descriptor.getElementDescriptor(0)
        require(isJsonObjectKey(key)) {
            "The key of a map in a tool's arguments must be a non-nullable primitive or an enum, " +
                "but it is ${key.serialName} (${key.kind}). The arguments are read as a JSON " +
                "object, and only such a key can be one."
        }
        return buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("additionalProperties", schemaOf(descriptor.getElementDescriptor(1)))
        }
    }

    private fun isJsonObjectKey(descriptor: SerialDescriptor): Boolean =
        !descriptor.isNullable &&
            (descriptor.kind is PrimitiveKind || descriptor.kind == SerialKind.ENUM)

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
