package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.feature.calendarSync.domain.model.EventBoundary
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlin.time.Instant

/**
 * The window an event occupies: when it starts and when it ends.
 *
 * The boundaries are typed: an all-day window is a pair of [EventBoundary.Day] and a timed
 * one a pair of [EventBoundary.Moment]. The kind of the window is therefore not a separate
 * fact that can disagree with the boundaries it describes.
 */
data class EventWindow(val start: EventBoundary, val end: EventBoundary)

/**
 * The window the app gives a task's event when nothing else says.
 *
 * ## The rule
 *
 * - a task with a time: the event starts at that time and lasts an hour;
 * - a task with a date but no time: the event is all-day, from that day to the
 *   next;
 * - a task with no date at all: **no window of its own** — there is nothing to put on a
 *   calendar, and an event without a start is not an event. The caller decides whether
 *   that is the end of the matter or whether the task gets a fallback day; see
 *   [forTask] and [forTaskOrToday].
 *
 * ## The two ways of asking
 *
 * - [forTask] answers for a task that has a date: a date and no time is an all-day
 *   event, a date and a time is a timed one, and **no date is no window at all** — it
 *   returns null rather than inventing a day.
 * - [forTaskOrToday] answers for a task that may have no date: it is [forTask] with a
 *   fallback — a task with no date of its own gets an all-day event on `today`. The
 *   fallback lives here, next to the rule it belongs to, because the device calendar has
 *   always given such a task a place and the two paths must not drift apart.
 *
 * ## Why the app has an opinion about the length at all
 *
 * The device calendar has always given a timed task an hour. Google needs an
 * end for a different reason: its API rejects an event that has a start and no
 * end, and it does not invent one. So the end of a new event comes from the
 * same rule the device calendar uses — one rule, in one place, rather than a
 * second length invented for the Google path.
 *
 * This is the *default* window, not a claim about the user's day. It is only
 * used for an event the app creates; an event that already exists keeps the
 * end it has.
 */
object DefaultEventWindow {
    /** How long a timed event lasts when the app creates it. */
    const val DEFAULT_DURATION_MS = 3_600_000L

    /**
     * The window for a dated task, or null when the task has no date to start
     * from.
     *
     * @param dueDate the day the work happens; null means the task has no place
     *   on a calendar at all.
     * @param dueTime the moment of the day; null means an all-day event.
     * @param timeZone the zone the event is written in.
     */
    fun forTask(
        dueDate: LocalDate?,
        dueTime: LocalTime?,
        timeZone: TimeZone,
    ): EventWindow? {
        if (dueDate == null) return null
        return windowOn(dueDate, dueTime, timeZone)
    }

    /**
     * The window for a task, falling back to today when the task has no date of its own.
     *
     * The fallback is the device calendar's rule for such a task — all-day, today — and it
     * is here so the two paths cannot drift apart. It exists because a calendar entry has
     * to start somewhere: a task with no date is still work, and the device calendar has
     * always given it a place.
     */
    fun forTaskOrToday(
        dueDate: LocalDate?,
        dueTime: LocalTime?,
        today: LocalDate,
        timeZone: TimeZone,
    ): EventWindow = forTask(dueDate, dueTime, timeZone) ?: forToday(today)

    /**
     * The window for a task with no date of its own: all-day, today.
     *
     * The device calendar has always given such a task a place — today, all
     * day — so a task with no date is not lost there.
     */
    fun forToday(today: LocalDate): EventWindow = windowOn(today, null, TimeZone.UTC)

    private fun windowOn(
        date: LocalDate,
        dueTime: LocalTime?,
        timeZone: TimeZone,
    ): EventWindow {
        val allDay = dueTime == null
        val start =
            if (allDay) {
                // A calendar day, not a moment: an all-day event starts on that day in
                // every zone, and turning it into an instant here is what made the date
                // slide by one when it was written back out in another zone.
                EventBoundary.Day(date)
            } else {
                EventBoundary.Moment(
                    LocalDateTime(
                        year = date.year,
                        month = date.month,
                        day = date.day,
                        hour = dueTime.hour,
                        minute = dueTime.minute,
                        second = 0,
                        nanosecond = 0,
                    ).toInstant(timeZone),
                )
            }
        val end =
            if (allDay) {
                // The end of an all-day event is the start of the next day, so
                // the event covers the day and not a sliver of the next one.
                EventBoundary.Day(date.plus(1, DateTimeUnit.DAY))
            } else {
                EventBoundary.Moment(
                    Instant.fromEpochMilliseconds(
                        (start as EventBoundary.Moment).instant.toEpochMilliseconds() + DEFAULT_DURATION_MS,
                    ),
                )
            }
        return EventWindow(start = start, end = end)
    }
}
