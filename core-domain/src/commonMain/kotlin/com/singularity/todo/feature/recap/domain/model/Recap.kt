package com.singularity.todo.feature.recap.domain.model

import com.singularity.todo.core.ids.RecapId
import com.singularity.todo.core.serialization.WireNamed
import com.singularity.todo.core.serialization.parseWireNameOrNull
import kotlin.time.Instant

/**
 * How long the period a recap covers lasts.
 *
 * The period is a property of the recap, not of the screen that reads it: a recap
 * written for a week says so even after the user switches the screen to days, and
 * a recap written for a day is not a day of a week.
 *
 * The stored spelling is a contract, not the constant's name — see
 * [com.singularity.todo.core.serialization.WireNamed].
 */
enum class RecapPeriod(
    override val wireName: String,
    /**
     * How many closed periods are recapped when the user reads them.
     *
     * The bound is what keeps a device that was off for a month from writing a
     * month of recaps at once: a fortnight of days, and eight weeks of weeks.
     */
    val catchUpLimit: Int,
) : WireNamed {
    /** One calendar day, in the user's own zone. */
    Day("day", catchUpLimit = 14),

    /** Seven calendar days, starting on Monday, in the user's own zone. */
    Week("week", catchUpLimit = 8),
    ;

    companion object {
        /**
         * The period a stored value names, or null when the value names none of them.
         *
         * Null rather than a default: a row written by a build that knew a period we
         * do not is a row we cannot read, and reading it as a day would put a
         * week-long recap on the screen as if it covered one day.
         */
        fun fromStorageValue(value: String): RecapPeriod? = parseWireNameOrNull<RecapPeriod>(value)
    }
}

/**
 * The slice of time a recap covers.
 *
 * Half-open: the window starts at [start] and ends at [end], and the end belongs
 * to the next window. Two windows that share an end and a start therefore cover
 * every instant exactly once — the boundary instant is counted by one period
 * only, and a task completed at midnight belongs to the day that just began.
 */
data class RecapWindow(val start: Instant, val end: Instant)

/**
 * What the user did inside a window — the facts a recap is made of.
 *
 * The facts, not the sentences: the wording belongs to the screen, which reads
 * the user's language, and a recap that stored its own sentences would show them
 * in the language the recap was written in.
 */
data class RecapActivity(
    /**
     * The tasks that were completed inside the window, newest first.
     *
     * The list is bounded: it is the illustration of the recap, and it is not
     * the count. [tasksCompleted] is the count.
     */
    val completedTasks: List<CompletedTaskFact>,
    /** How many tasks were completed inside the window. */
    val tasksCompleted: Int,
    /** How many notes were written inside the window. */
    val notesCreated: Int,
    /** How many minutes were tracked inside the window. */
    val trackedMinutes: Int,
)

/**
 * One completed task, as a recap remembers it.
 *
 * The title and the project name are the user's own words, so they are stored as
 * they were when the period closed. A task renamed afterwards keeps the name it
 * had in the recap — the recap is a record of that period, not a second copy of
 * the task list.
 */
data class CompletedTaskFact(val title: String, val projectName: String?)

/**
 * A recap of one period.
 *
 * @param window the period the recap covers.
 * @param generatedAt when the recap was written. A period that closed yesterday
 *   and a period that closed last month both carry the moment they were written,
 *   so the screen can say when a recap appeared.
 * @param highlights the titles of the completed tasks, in the order they were
 *   completed. The list is bounded by the composer, so a day with forty
 *   completions does not push the rest of the recap off the screen.
 */
data class Recap(
    val id: RecapId,
    val period: RecapPeriod,
    val window: RecapWindow,
    val generatedAt: Instant,
    val tasksCompleted: Int,
    val notesCreated: Int,
    val minutesTracked: Int,
    val highlights: List<String>,
)
