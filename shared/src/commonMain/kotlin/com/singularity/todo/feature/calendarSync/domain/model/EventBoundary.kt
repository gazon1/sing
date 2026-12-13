package com.singularity.todo.feature.calendarSync.domain.model

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * Where an event begins or ends, in the two shapes a calendar actually has.
 *
 * ## Why this is not an [Instant] plus a boolean
 *
 * An all-day event does not begin at a moment — it begins at a *calendar day*, and that day
 * is the same day in every time zone. Representing it as an [Instant] forced two wrong
 * conversions on the way in and out:
 *
 * - writing one took the local midnight of the device's zone and then truncated the UTC
 *   rendering of it, so in UTC+4 the event landed on the previous day;
 * - reading one took Google's `2026-09-16` as a moment in the device's zone, so in UTC-7 it
 *   arrived as the previous day again.
 *
 * The kind is carried by the type here, so a caller cannot read a day as a moment by
 * forgetting a flag, and the conversions happen once, at the boundary that needs them.
 *
 * ## The end of an all-day event is exclusive
 *
 * Google stores the end of an all-day event as the *start of the next day*: an event on the
 * 16th ends on the 17th. [Day] therefore means «this calendar day», and an end written as a
 * [Day] is the first instant *not* covered by the event. Timed events have no such rule —
 * their end is the moment the event finishes.
 */
sealed interface EventBoundary {
    /** A calendar day, without a time of day. The end of an all-day event is exclusive. */
    data class Day(val date: LocalDate) : EventBoundary

    /** A moment in time. */
    data class Moment(val instant: Instant) : EventBoundary
}

/** True for a calendar-day boundary, false for a moment. */
val EventBoundary.isAllDay: Boolean
    get() = this is EventBoundary.Day

/**
 * The moment this boundary falls on, read in [timeZone].
 *
 * A [EventBoundary.Day] becomes the local midnight of that day: the device calendar stores
 * instants, and its own all-day flag is what carries the rest.
 */
fun EventBoundary.toInstant(timeZone: TimeZone): Instant =
    when (this) {
        is EventBoundary.Day -> date.atStartOfDayIn(timeZone)
        is EventBoundary.Moment -> instant
    }

/** The calendar day this boundary falls on, read in [timeZone]. */
fun EventBoundary.toLocalDate(timeZone: TimeZone): LocalDate =
    when (this) {
        is EventBoundary.Day -> date
        is EventBoundary.Moment -> instant.toLocalDateTime(timeZone).date
    }

/**
 * The time of day this boundary falls on, or null for a calendar day.
 *
 * An all-day event has no time of day: inventing midnight for it would make the task sort
 * and remind as if it were a meeting at 00:00.
 */
fun EventBoundary.toLocalTime(timeZone: TimeZone): LocalTime? =
    when (this) {
        is EventBoundary.Day -> null
        is EventBoundary.Moment -> instant.toLocalDateTime(timeZone).time
    }
