package com.singularity.todo.feature.calendar.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.datetime.TimeZone
import kotlin.time.Clock

/**
 * Dependencies injected into [CalendarViewModel].
 *
 * @param reminderRepo Provides [ReminderRepository.observeRecurringTaskIds] to enrich
 *   [com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi.isRecurring].
 * @param clock The clock the calendar reads "now" from.
 * @param timeZone The zone "now" is read in — the user's own wall clock, so the
 *   now-line sits on the hour the user sees on their own watch.
 *
 * The calendar's current date and current time are one reading of one clock in
 * one zone. The screen used to take the date from here and the hour from the
 * system clock inside the time grid, so a test could pin the date and not the
 * hour; and a time zone whose offset crossed midnight could put the now-line
 * on a day the header did not call today. Passing the clock and the zone
 * instead of a pre-computed date keeps the two readings together.
 *
 * `clock` was removed from here on 2026-10-05 and is back on 2026-12-15, for
 * the reason above: the date and the hour of the calendar have to be one
 * reading. It is a required parameter rather than a defaulted one — a default
 * `Clock.System` here would be exactly the machine-dependent reading the
 * injected clock is here to remove.
 */
data class CalendarDeps(
    val taskRepo: TaskRepository,
    val reminderRepo: ReminderRepository,
    val clock: Clock,
    val timeZone: TimeZone,
    val logger: Logger,
    /**
     * Where the picked days are written before the editor is opened.
     *
     * The draft is the only channel between the calendar and the editor: the
     * days travel in it, not in a route parameter, so they survive the death of
     * the process and never reach the back stack.
     */
    val draftStore: DraftStore,
)
