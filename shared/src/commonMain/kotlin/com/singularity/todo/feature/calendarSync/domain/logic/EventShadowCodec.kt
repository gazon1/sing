package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.core.serialization.StableJson
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Persists an [EventShadow] to a single string column.
 *
 * ## Why the shadow is stored as JSON and not as columns
 *
 * The shadow is a value only the merge reads, and it will gain fields as the mapped set
 * grows. One JSON column means a new field does not need a migration, a DAO change, or an
 * `AutoMigrationSpec` — the merge already treats each field independently, so a new one is
 * additive there. The alternative (one nullable column per field) would put a schema
 * migration in front of every future field the merge learns to reason about.
 *
 * ## Why round-tripping is exact, including "absent"
 *
 * The merge distinguishes a field that was never recorded from one recorded as absent, so a
 * lossy format would silently turn "unknown" into "deleted" and produce conflicts — or,
 * worse, pushes — the user never asked for. Every field is therefore written explicitly as
 * a JSON key, using [JsonNull] rather than omission, so `null` and "key not present" stay
 * distinguishable on the way back in.
 *
 * ## Why the boundaries are written in a typed form
 *
 * A boundary is either a calendar day or a moment, and the two must not come back as each
 * other: a day read as a moment is a day that slides to its neighbour in every zone but
 * UTC. The typed form, and the reading of the rows written before it, live in
 * [EventBoundaryJson].
 */
object EventShadowCodec {
    private const val KEY_TITLE = "title"
    private const val KEY_DESCRIPTION = "description"
    private const val KEY_STARTS_AT = "startsAt"
    private const val KEY_ENDS_AT = "endsAt"
    private const val KEY_ALL_DAY = "allDay"
    private const val KEY_LOCATION = "location"
    private const val KEY_RECURRENCE = "recurrenceRule"

    /** Encodes [shadow] for storage. [decodeOrEmpty] of the result equals the input. */
    fun encode(shadow: EventShadow): String =
        buildJsonObject {
            put(KEY_TITLE, shadow.title.toJsonElement())
            put(KEY_DESCRIPTION, shadow.description.toJsonElement())
            put(KEY_STARTS_AT, EventBoundaryJson.encode(shadow.startsAt))
            put(KEY_ENDS_AT, EventBoundaryJson.encode(shadow.endsAt))
            put(KEY_LOCATION, shadow.location.toJsonElement())
            put(KEY_RECURRENCE, shadow.recurrenceRule.toJsonElement())
        }.toString()

    /**
     * Decodes a stored shadow, or returns [EventShadow.emptyShadow] when it cannot be read.
     *
     * An unreadable shadow deliberately becomes *unknown* rather than *empty-but-known*.
     * The merge treats the two differently: unknown refuses to push, whereas an
     * all-fields-absent-but-known shadow would read as "Google has no description and we
     * have no description" and could conclude the user deleted it.
     */
    fun decodeOrEmpty(json: String?): EventShadow {
        if (json.isNullOrBlank()) return EventShadow.emptyShadow()
        val obj =
            runCatching { StableJson.parseToJsonElement(json).jsonObject }.getOrNull()
                ?: return EventShadow.emptyShadow()
        // The legacy rows wrote the boundaries as epoch millis and kept the all-day flag
        // beside them, so they are still read that way: a row written before the typed
        // form must not become unreadable, and it must not turn into an event of a
        // different kind.
        val allDay = obj.readBoolean(KEY_ALL_DAY)
        return EventShadow(
            title = obj.readString(KEY_TITLE),
            description = obj.readString(KEY_DESCRIPTION),
            startsAt = EventBoundaryJson.decode(obj[KEY_STARTS_AT], allDay),
            endsAt = EventBoundaryJson.decode(obj[KEY_ENDS_AT], allDay),
            location = obj.readString(KEY_LOCATION),
            recurrenceRule = obj.readString(KEY_RECURRENCE),
        )
    }

    private fun String?.toJsonElement(): JsonPrimitive = this?.let(::JsonPrimitive) ?: JsonNull

    private fun JsonObject.primitiveOrNull(key: String): JsonPrimitive? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }

    private fun JsonObject.readString(key: String): String? = primitiveOrNull(key)?.content

    private fun JsonObject.readBoolean(key: String): Boolean? = primitiveOrNull(key)?.booleanOrNull
}
