package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The contract's value algebra, on the application's wire.
 *
 * ## Why the two shapes are not the same shape
 *
 * The contract carries values in an algebra of its own: an explicit null is a value,
 * a missing key is not, and a number keeps the exact decimal text the producer sent.
 * The application's wire carries JSON, where a number is a number and a null is a
 * null. The two are converted here, in one place, so that no other file has to know
 * how a number survives a round trip.
 *
 * ## The number is the interesting one
 *
 * A JSON number is read as its literal text and written back as that text, never
 * through a floating-point type: `1.10` and `1.1` are the same number and different
 * texts, and a document that round-trips through a `Double` loses the difference
 * between them. The contract's `Number` holds the text for exactly this reason, and
 * this converter is the boundary where the text is kept.
 *
 * A number that is not canonical decimal text — a value this build did not expect —
 * travels as text rather than as a number. The alternative is to refuse the whole
 * document over one literal, and a document that carries one strange number is still
 * a document whose other fields are readable.
 */
internal object SyncEngineValues {
    /**
     * The canonical decimal text the contract accepts as a number.
     *
     * The same shape the contract validates: an optional minus sign, an integer part
     * that is a single zero or a non-zero digit followed by digits, an optional
     * fraction and an optional exponent.
     */
    private val CANONICAL_DECIMAL = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

    /** The contract's value as the application's wire value. */
    fun toJson(value: SyncValue): JsonElement =
        when (value) {
            is SyncValue.Null -> JsonNull

            is SyncValue.Text -> JsonPrimitive(value.value)

            is SyncValue.BooleanValue -> JsonPrimitive(value.value)

            // The literal text is parsed, not converted: parsing keeps the digits the
            // producer wrote, and a number written as `1.50` stays `1.50`.
            is SyncValue.Number -> Json.parseToJsonElement(value.raw)

            is SyncValue.ArrayValue -> JsonArray(value.values.map { toJson(it) })

            is SyncValue.ObjectValue -> JsonObject(value.fields.mapValues { toJson(it.value) })
        }

    /** The application's wire value as the contract's value. */
    fun fromJson(element: JsonElement): SyncValue =
        when (element) {
            is JsonNull -> SyncValue.Null
            is JsonObject -> SyncValue.ObjectValue(element.mapValues { fromJson(it.value) })
            is JsonArray -> SyncValue.ArrayValue(element.map { fromJson(it) })
            is JsonPrimitive -> primitiveToValue(element)
        }

    /** A JSON primitive, told apart by what it says rather than by how it was written. */
    private fun primitiveToValue(primitive: JsonPrimitive): SyncValue =
        when {
            primitive.isString -> SyncValue.Text(primitive.content)
            primitive.content == "true" -> SyncValue.BooleanValue(true)
            primitive.content == "false" -> SyncValue.BooleanValue(false)
            CANONICAL_DECIMAL.matches(primitive.content) -> SyncValue.Number(primitive.content)
            else -> SyncValue.Text(primitive.content)
        }
}
