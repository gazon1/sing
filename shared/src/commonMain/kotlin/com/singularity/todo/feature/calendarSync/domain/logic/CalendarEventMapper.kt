package com.singularity.todo.feature.calendarSync.domain.logic

import com.singularity.todo.feature.calendarSync.domain.model.CalendarSyncEvent
import com.singularity.todo.feature.calendarSync.domain.model.isAllDay
import com.singularity.todo.feature.calendarSync.domain.model.toInstant
import com.singularity.todo.feature.reminders.Reminder
import com.singularity.todo.feature.tasks.domain.TaskLinkSpec
import com.singularity.todo.feature.tasks.domain.model.Task
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Pure mapper: Task (+ optional Reminder) → [CalendarSyncEvent].
 *
 * Does NOT interact with the system calendar — only transforms domain objects
 * into the format required by [CalendarProviderPort].
 */
object CalendarEventMapper {
    /**
     * Maps [task] to a [CalendarSyncEvent] for [targetCalendarId].
     *
     * - If [reminder] is provided and has a [Reminder.recurringPattern],
     *   an RRULE is generated via [RruleGenerator].
     * - The window comes from [DefaultEventWindow], the one rule the app has
     *   about how long an event it creates lasts: a timed task gets an hour, an
     *   all-day task gets the day, and a task with no date gets today.
     */
    fun mapToEvent(
        task: Task,
        reminder: Reminder?,
        targetCalendarId: String,
        existingEventId: Long?,
    ): CalendarSyncEvent {
        val tz = TimeZone.currentSystemDefault()
        val window =
            DefaultEventWindow.forTaskOrToday(
                task.dueDate,
                task.dueTime,
                todayInSystemZone(tz),
                tz,
            )
        // The device calendar stores instants; the window keeps calendar days as days until
        // here, so an all-day event lands on its own date in whatever zone the device is in.
        val startMs = window.start.toInstant(tz).toEpochMilliseconds()
        val endMs = window.end.toInstant(tz).toEpochMilliseconds()

        val rrule =
            reminder?.recurringPattern?.let { pattern ->
                RecurrenceRuleMapper
                    .map(pattern)
                    ?.let { rule ->
                        RruleGenerator.generate(rule)
                    }
            }

        // Strip any existing deep-link to avoid doubling on re-sync.
        // The link format is owned by the tasks feature — the calendar sync only
        // writes it, it does not define it.
        val deepLink = TaskLinkSpec.uri(task.id)
        val rawDescription =
            task.description
                ?: ""
        val strippedDescription =
            rawDescription
                .substringBefore(deepLink)
                .trimEnd()
        val description =
            buildString {
                if (strippedDescription.isNotBlank()) {
                    append(strippedDescription)
                    append("\n\n")
                }
                append(deepLink)
            }

        val event =
            CalendarSyncEvent(
                taskId = task.id,
                calendarId = targetCalendarId,
                eventId = existingEventId,
                title = task.title,
                description = description,
                startMs = startMs,
                endMs = endMs,
                allDay = window.start.isAllDay,
                rrule = rrule,
                color = task.accentColor,
            )
        return event.copy(checksum = event.checksum())
    }

    private fun todayInSystemZone(tz: TimeZone): LocalDate =
        kotlin.time.Instant
            .fromEpochMilliseconds(System.currentTimeMillis())
            .toLocalDateTime(tz)
            .date
}
