package com.singularity.todo.sync.proto.v1

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull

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
 *
 * ## Numbers are carried as they were written
 *
 * A JSON number is a decimal, and a decimal has as many digits as it has. A
 * `double` has about sixteen, so a number carried by a `double` is a number
 * that has already been rounded - and a document that changed its number on the
 * way to the server is a document that changed. The contract therefore carries
 * a number either as an exact integer (`int_value`, for the whole numbers that
 * fit) or as its own decimal text (`decimal_value`, for everything else), and
 * the text is the text JSON wrote: "0.10000000000000001" is that, and
 * "9223372036854775808" is that.
 *
 * ## An absent value inside a collection is not a null
 *
 * A document's field that is absent stays absent, and a document's element that
 * is absent is not something JSON can say - so the mapping refuses it instead
 * of quietly writing a `null` where the user's document said nothing.
 */

/**
 * The JSON this value stands for, or `null` when the value is absent.
 *
 * A `null` here means ABSENT, and it is not the same as the JSON `null` this
 * returns for a value whose kind is `null_value`. The caller that has a place
 * for an absent value says so; the caller that does not gets the JSON `null`,
 * which is what the storage format has for it.
 *
 * @throws MalformedValueException when the value carries something this
 *   contract cannot turn into JSON without changing it - a number whose text is
 *   not a number, or an absent element inside an array.
 */
fun Value?.toJsonOrNull(): JsonElement? {
    val value = this ?: return null
    return if (value.isAbsent()) null else value.toJsonElement()
}

/**
 * The JSON this object stands for, or `null` when the object is absent.
 *
 * A field whose value is absent is left out: the object says what it says, and
 * a field that is not there is not a field that is null.
 *
 * @throws MalformedValueException when a field carries something this contract
 *   cannot turn into JSON without changing it.
 */
fun ValueObject?.toJsonOrNull(): JsonObject? =
    this?.let { obj ->
        JsonObject(obj.fields.mapNotNull { (name, value) -> value.toJsonOrNull()?.let { name to it } }.toMap())
    }

/**
 * The value a JSON element stands for, or `null` when the element is absent.
 *
 * A JSON `null` becomes the value whose kind is `null_value` — present and
 * null — and an absent element (`null` here) stays absent.
 */
fun JsonElement?.toValueOrNull(): Value? =
    when (this) {
        null -> null
        else -> toValue()
    }

/**
 * The value a JSON element stands for.
 *
 * The element is there, so the value is there: a JSON `null` is a value whose
 * kind is `null_value`, and everything else is a value of its own kind.
 */
fun JsonElement.toValue(): Value =
    when (this) {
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
                        values = map { it.toValue() },
                    ),
            )
        }

        is JsonObject -> {
            Value(
                object_value =
                    ValueObject(
                        fields = mapValues { (_, value) -> value.toValue() },
                    ),
            )
        }
    }

/**
 * The value a JSON object stands for, or `null` when the object is absent.
 */
fun JsonObject?.toValueObjectOrNull(): ValueObject? =
    this?.let { obj ->
        ValueObject(
            fields = mapValues { (_, value) -> value.toValue() },
        )
    }

/**
 * Whether the value is absent: no case of the oneof is set.
 */
private fun Value.isAbsent(): Boolean =
    null_value == null &&
        bool_value == null &&
        int_value == null &&
        decimal_value == null &&
        string_value == null &&
        list_value == null &&
        object_value == null

/**
 * The JSON this value stands for.
 *
 * The value is present, so this cannot answer "absent": an absent element
 * inside an array is a thing JSON cannot say, and it is refused rather than
 * written as a `null`.
 */
private fun Value.toJsonElement(): JsonElement =
    when {
        null_value != null -> {
            JsonNull
        }

        bool_value != null -> {
            JsonPrimitive(bool_value)
        }

        int_value != null -> {
            JsonPrimitive(int_value)
        }

        decimal_value != null -> {
            decimal_value.toJsonNumber()
        }

        string_value != null -> {
            JsonPrimitive(string_value)
        }

        list_value != null -> {
            JsonArray(list_value.values.map { it.toJsonElementOrThrow() })
        }

        object_value != null -> {
            JsonObject(
                object_value.fields
                    .mapNotNull { (name, value) -> value.toJsonOrNull()?.let { name to it } }
                    .toMap(),
            )
        }

        else -> {
            throw MalformedValueException("A value with no case is absent, and an array cannot hold an absent element.")
        }
    }

/**
 * The JSON this value stands for, refusing a value that is not there.
 */
private fun Value.toJsonElementOrThrow(): JsonElement =
    if (isAbsent()) {
        throw MalformedValueException(
            "An array cannot hold an absent element: the element is not there, and a null would say something else.",
        )
    } else {
        toJsonElement()
    }

/**
 * The JSON number this decimal text stands for.
 *
 * The text is the number's own decimal form, and it is checked against the
 * JSON number grammar before it is used: a peer cannot put anything but a
 * number in this case, and what arrives is what the document said.
 */
@OptIn(ExperimentalSerializationApi::class)
private fun String.toJsonNumber(): JsonElement {
    if (!JSON_NUMBER.matches(this)) {
        throw MalformedValueException("The number '$this' is not a JSON number.")
    }
    return JsonUnquotedLiteral(this)
}

/**
 * The JSON number grammar, exactly as the JSON standard writes it.
 */
private val JSON_NUMBER: Regex = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/**
 * A JSON primitive as a contract value.
 *
 * The order of the cases is the order of the JSON types: a string is a string
 * even when it reads like a number (`"1"` is a string, and a document that
 * means "1" and a document that means 1 are different documents), a boolean is
 * a boolean, a whole number that fits a signed 64-bit integer is an integer,
 * and every other number keeps its own decimal text.
 *
 * A number that does not fit the integer field is NOT rounded into a double:
 * it keeps the text JSON wrote, so the number that comes back is the number
 * that went in.
 */
private fun JsonPrimitive.toValue(): Value =
    when {
        isString -> Value(string_value = content)
        booleanOrNull != null -> Value(bool_value = booleanOrNull)
        else -> content.toNumberValue()
    }

/**
 * The number a JSON text stands for, read as text and not as a number of some
 * other type.
 *
 * The JSON grammar lets a number be written in more than one way - "100" and
 * "1e2" are the same number and two different texts - and a library that
 * parses a number into a machine number has already rounded it by the time it
 * is written down again. So the text is the thing that is read here: it goes
 * into the integer field only when it IS the spelling of a whole number that
 * fits a signed 64-bit integer, and into the decimal field otherwise, exactly
 * as it was written.
 *
 * A text that is not a number at all is refused: it would be written into the
 * document as JSON, and the document would stop being JSON.
 */
private fun String.toNumberValue(): Value {
    if (!JSON_NUMBER.matches(this)) {
        throw MalformedValueException("The number '$this' is not a JSON number.")
    }
    val asLong = toLongOrNull()
    return if (asLong != null && asLong.toString() == this) {
        Value(int_value = asLong)
    } else {
        Value(decimal_value = this)
    }
}
