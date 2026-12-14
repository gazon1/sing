package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlin.time.Instant

/**
 * The stored form of one event boundary.
 *
 * A boundary is either a calendar day or a moment, and the two must not come back as each
 * other: a day read as a moment is a day that slides to its neighbour in every zone but
 * UTC. So a boundary is written as an object that names its kind — `{"day": "…"}` or
 * `{"moment": …}` — rather than as a bare number with a flag beside it.
 *
 * Rows written before that form are still read: they hold epoch millis and an `allDay`
 * flag on the row, and [decode] accepts both, so an installed app does not lose its record
 * of what Google last held.
 */
internal object EventBoundaryJson {
    private const val KEY_DAY = "day"
    private const val KEY_MOMENT = "moment"

    /**
     * A boundary, written so that its kind survives the round trip.
     *
     * A calendar day goes out as `{"day": "yyyy-MM-dd"}` and a moment as
     * `{"moment": <epoch millis>}`. The two are told apart by the shape, not by a flag
     * beside them, so a day can never come back as a moment.
     */
    fun encode(boundary: EventBoundary?): JsonElement =
        when (boundary) {
            null -> {
                JsonNull
            }

            is EventBoundary.Day -> {
                buildJsonObject { put(KEY_DAY, JsonPrimitive(boundary.date.toString())) }
            }

            is EventBoundary.Moment -> {
                buildJsonObject { put(KEY_MOMENT, JsonPrimitive(boundary.instant.toEpochMilliseconds())) }
            }
        }

    /**
     * Reads a boundary, in either the typed form or the legacy one.
     *
     * The legacy form is a plain epoch-millis number with the all-day flag on the row. A
     * legacy all-day boundary was the UTC midnight of the day Google held — Google's own
     * date-only value read as a midnight — so the day it names is recovered exactly. The
     * next write replaces the row with the typed form, which is exact by construction.
     *
     * @param legacyAllDay the all-day flag of a row written before the typed form.
     */
    fun decode(
        element: JsonElement?,
        legacyAllDay: Boolean?,
    ): EventBoundary? {
        if (element == null) return null
        if (element is JsonObject) return element.decodeTyped()
        val millis = (element as? JsonPrimitive)?.longOrNull ?: return null
        val instant = Instant.fromEpochMilliseconds(millis)
        return if (legacyAllDay == true) {
            EventBoundary.Day(instant.toLocalDateTime(TimeZone.UTC).date)
        } else {
            EventBoundary.Moment(instant)
        }
    }

    private fun JsonObject.decodeTyped(): EventBoundary? {
        (this[KEY_DAY] as? JsonPrimitive)?.content?.let { text ->
            runCatching { LocalDate.parse(text) }.getOrNull()?.let { return EventBoundary.Day(it) }
        }
        (this[KEY_MOMENT] as? JsonPrimitive)?.longOrNull?.let { millis ->
            return EventBoundary.Moment(Instant.fromEpochMilliseconds(millis))
        }
        return null
    }
}
