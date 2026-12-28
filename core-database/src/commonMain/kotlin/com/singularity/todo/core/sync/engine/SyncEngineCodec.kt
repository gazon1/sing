package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * How the adapter writes the contract's values into the columns it shares with the
 * app's own sync path.
 *
 * ## The columns are shared, the formats are not
 *
 * The outbox, the shadow and the shelf are the app's tables, and they already carry a
 * payload: the app's own push path writes its patch there, and the app's own pull path
 * writes the entity state there. The engine's values are a different shape — a
 * contract patch, a field map — and the two cannot be told apart by their shape alone:
 * both are JSON objects, and both may hold a "fields" key.
 *
 * So the adapter writes an **envelope**: a JSON object with one marker key whose value
 * is the contract's own JSON. The marker is what tells the two apart, and it is checked
 * on the way in: a column that does not carry the marker is not the adapter's payload,
 * and the adapter reads it as absent rather than as something it wrote.
 *
 * ## Why not a new table
 *
 * A second table would be cleaner to read and would change the schema, which this work
 * is not allowed to do: the tables are the app's, the migrations are the app's, and a
 * schema change needs its own finding and its own migration plan. The envelope keeps
 * the columns, the keys and the migrations exactly as they are.
 *
 * ## What the envelope costs
 *
 * A row written by the adapter is not readable by the app's own path, and a row written
 * by the app's own path is not readable by the adapter. That is deliberate, and it is
 * temporary: the two paths are two implementations of the same job, and the composition
 * issue decides which one owns the tables. Until then they must not read each other's
 * rows, and the marker is what keeps them apart.
 */
internal object SyncEngineCodec {
    /** The marker key of an envelope that carries an outbound patch. */
    private const val PATCH_KEY: String = "syncEnginePatch"

    /** The marker key of an envelope that carries a field map. */
    private const val FIELDS_KEY: String = "syncEngineFields"

    /** The marker key of an envelope that carries a single value. */
    private const val VALUE_KEY: String = "syncEngineValue"

    /** The serializer of a field map. */
    private val fieldsSerializer = MapSerializer(String.serializer(), SyncValue.serializer())

    /** The JSON the adapter writes and reads. */
    private val json =
        Json {
            // The value algebra of the contract tells an absent field from an explicit
            // null, and both survive the round trip: a null is a value of the algebra,
            // not a missing key, and the default settings keep it that way.
            explicitNulls = true
        }

    /** The stored form of an outbound patch. */
    fun encodePatch(patch: SyncPatch): String =
        envelope(PATCH_KEY, json.encodeToJsonElement(SyncPatch.serializer(), patch))

    /**
     * The patch a stored payload carries, or null when the payload is not one.
     *
     * Null rather than an exception: a column that carries something else — the app's
     * own payload, a row that was never written by this adapter — is not a failure of
     * the adapter, it is a row this adapter does not own.
     */
    fun decodePatch(payload: String): SyncPatch? {
        val inner = innerElement(payload, PATCH_KEY) ?: return null
        return runCatching { json.decodeFromJsonElement(SyncPatch.serializer(), inner) }.getOrNull()
    }

    /** The stored form of a field map. */
    fun encodeFields(fields: Map<String, SyncValue>): String =
        envelope(FIELDS_KEY, json.encodeToJsonElement(fieldsSerializer, fields))

    /**
     * The field map a stored payload carries, or null when the payload is not one.
     *
     * Null for a column that carries the app's own entity state: that state is not a
     * field map and cannot be read as one.
     */
    fun decodeFields(payload: String?): Map<String, SyncValue>? {
        if (payload == null) return null
        val inner = innerElement(payload, FIELDS_KEY) ?: return null
        return runCatching { json.decodeFromJsonElement(fieldsSerializer, inner) }.getOrNull()
    }

    /** The stored form of a single value — the unreadable payload of an inbound event. */
    fun encodeValue(value: SyncValue): String =
        envelope(VALUE_KEY, json.encodeToJsonElement(SyncValue.serializer(), value))

    /** The value a stored payload carries, or null when the payload is not one. */
    fun decodeValue(payload: String?): SyncValue? {
        if (payload == null) return null
        val inner = innerElement(payload, VALUE_KEY) ?: return null
        return runCatching { json.decodeFromJsonElement(SyncValue.serializer(), inner) }.getOrNull()
    }

    /** The envelope: one marker key, and the value under it. */
    private fun envelope(
        key: String,
        value: JsonElement,
    ): String = buildJsonObject { put(key, value) }.toString()

    /**
     * The value under the marker key of a stored payload.
     *
     * A payload that is not JSON at all, or that carries no marker, yields null: the
     * column holds something this adapter did not write.
     */
    private fun innerElement(
        payload: String,
        key: String,
    ): JsonElement? {
        val parsed = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject ?: return null
        return parsed[key]
    }
}
