package com.singularity.todo.sync.proto.v1

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/*
 * The contract's value type, and JSON — the format the documents are stored in.
 *
 * ## Why the mapping lives in the contract module
 *
 * The value is the contract's own type, and JSON is the format PostgreSQL keeps
 * the documents in. Neither of them belongs to the application's models, so the
 * mapping between them does not either: a module that mapped JSON onto the
 * contract would have to know what a Task is to do it, and the contract is
 * exactly the thing that must not know that.
 *
 * ## The three states of a value
 *
 * JSON has two - a value, and the absence of one - and the contract has three:
 * absent, null, and a value of some kind. The mapping keeps all three apart:
 *
 *   * ABSENT - no oneof case is set. There is no JSON for this, so the mapping
 *     answers `null` and the caller decides what an absent value means.
 *   * NULL - the `null_value` case is set. JSON's `null`.
 *   * A VALUE - a case of the other kinds. JSON's number, string, boolean,
 *     array or object.
 *
 * The one that is easy to lose is the first: an absent value and a null value
 * are different statements about a document, and a mapping that turned one into
 * the other would let a transport change what a user's data says.
 */

/**
 * The JSON this value stands for, or `null` when the value is absent.
 *
 * A `null` here means ABSENT, and it is not the same as the JSON `null` this
 * returns for a value whose kind is `null_value`. The caller that has a place
 * for an absent value says so; the caller that does not gets the JSON `null`,
 * which is what the storage format has for it.
 */
fun Value?.toJsonOrNull(): JsonElement? {
    val value = this ?: return null
    return when {
        value.null_value != null -> {
            JsonNull
        }

        value.bool_value != null -> {
            JsonPrimitive(value.bool_value)
        }

        value.int_value != null -> {
            JsonPrimitive(value.int_value)
        }

        value.double_value != null -> {
            JsonPrimitive(value.double_value)
        }

        value.string_value != null -> {
            JsonPrimitive(value.string_value)
        }

        value.list_value != null -> {
            JsonArray(value.list_value.values.map { it.toJsonOrNull() ?: JsonNull })
        }

        value.object_value != null -> {
            JsonObject(
                value.object_value.fields.mapValues { (_, field) -> field.toJsonOrNull() ?: JsonNull },
            )
        }

        // No case is set: the value is ABSENT.
        else -> {
            null
        }
    }
}

/**
 * The value a JSON element stands for, or `null` when the element is absent.
 *
 * A JSON `null` becomes the value whose kind is `null_value` — present and
 * null — and an absent element (`null` here) stays absent.
 */
fun JsonElement?.toValueOrNull(): Value? =
    when (this) {
        null -> {
            null
        }

        JsonNull -> {
            Value(null_value = NullValue())
        }

        is JsonPrimitive -> {
            toValue()
        }

        is JsonArray -> {
            Value(
                list_value =
                    ValueList(
                        values = map { it.toValueOrNull() ?: Value(null_value = NullValue()) },
                    ),
            )
        }

        is JsonObject -> {
            Value(
                object_value =
                    ValueObject(
                        fields =
                            mapValues { (_, value) ->
                                value.toValueOrNull() ?: Value(null_value = NullValue())
                            },
                    ),
            )
        }
    }

/**
 * The JSON this object stands for, or `null` when the object is absent.
 */
fun ValueObject?.toJsonOrNull(): JsonObject? =
    this?.let { obj ->
        JsonObject(obj.fields.mapValues { (_, value) -> value.toJsonOrNull() ?: JsonNull })
    }

/**
 * The value a JSON object stands for, or `null` when the object is absent.
 */
fun JsonObject?.toValueObjectOrNull(): ValueObject? =
    this?.let { obj ->
        ValueObject(
            fields =
                obj.mapValues { (_, value) ->
                    value.toValueOrNull() ?: Value(null_value = NullValue())
                },
        )
    }

/**
 * A JSON primitive as a contract value.
 *
 * The order of the cases is the order of the JSON types: a string is a string
 * even when it reads like a number (`"1"` is a string, and a document that
 * means "1" and a document that means 1 are different documents), a boolean is
 * a boolean, a whole number is an integer, and everything else is a number with
 * a fraction.
 *
 * A whole number too large for a signed 64-bit integer becomes a double, and
 * loses its last digits. That is a documented loss and not an accident: the
 * storage format has no place to keep it either, and the contract says so
 * rather than letting a peer discover it as a changed number.
 */
private fun JsonPrimitive.toValue(): Value =
    when {
        isString -> Value(string_value = content)
        booleanOrNull != null -> Value(bool_value = booleanOrNull)
        longOrNull != null -> Value(int_value = longOrNull)
        else -> Value(double_value = content.toDouble())
    }
