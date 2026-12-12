package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.collections.immutable.ImmutableList
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.jetbrains.compose.resources.stringArrayResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.date_list_separator
import singularity_todo.shared.generated.resources.date_pattern_chip_time
import singularity_todo.shared.generated.resources.date_pattern_due
import singularity_todo.shared.generated.resources.date_pattern_due_time
import singularity_todo.shared.generated.resources.date_pattern_month_year
import singularity_todo.shared.generated.resources.date_pattern_short
import singularity_todo.shared.generated.resources.date_pattern_short_year
import singularity_todo.shared.generated.resources.date_today
import singularity_todo.shared.generated.resources.date_tomorrow
import singularity_todo.shared.generated.resources.date_yesterday
import singularity_todo.shared.generated.resources.month_full
import singularity_todo.shared.generated.resources.month_short
import singularity_todo.shared.generated.resources.weekday_short

/**
 * The words one language writes dates with.
 *
 * The app used to name its months and weekdays in Russian inside the formatter
 * itself — `formatRussianDueDate` and its neighbours — so an English device read
 * "Пт, 30 окт 2026" next to "Add date" and "Save" (#1700, #1634). The names and the word order are
 * the bundle's business, so they live in the bundle, and this class is what a
 * caller is handed once they have been read from it.
 *
 * It is the same words, whichever screen asks for them, and it knows how to
 * write a date with them. That is what lets the GenUI function registry —
 * which is not a composable and must not become one — format a date the way
 * the rest of the app formats it: the registry is handed these words, and a
 * screen builds them from the bundle the resource locale selected.
 *
 * @param shortMonths The month names, January first.
 * @param fullMonths The month names in full, January first. A month title names
 *   the month; "Oct 2026" next to a grid of days is a second thing to decode.
 * @param shortWeekdays The weekday names, Monday first.
 * @param dueDatePattern The word order of a date with its weekday and its year.
 *   `%1$s` is the weekday, `%2$s` the day, `%3$s` the month, `%4$s` the year.
 * @param dueDateTimePattern The same, with `%5$s` the time.
 * @param shortDatePattern The word order of a date without a year: `%1$s` the
 *   day, `%2$s` the month.
 * @param shortDateYearPattern The same, with `%3$s` the year.
 * @param monthYearPattern The word order of a month title: `%1$s` the month,
 *   `%2$s` the year.
 * @param chipTimePattern The word order of a due-date chip that carries a time:
 *   `%1$s` the date, `%2$s` the time.
 * @param listSeparator What stands between two dates in a list.
 */
data class DateLabels(
    val shortMonths: List<String>,
    val fullMonths: List<String>,
    val shortWeekdays: List<String>,
    val today: String,
    val tomorrow: String,
    val yesterday: String,
    val dueDatePattern: String,
    val dueDateTimePattern: String,
    val shortDatePattern: String,
    val shortDateYearPattern: String,
    val monthYearPattern: String,
    val chipTimePattern: String,
    val listSeparator: String,
) {
    /**
     * A date as a row of a task list reads it: "Sat, 05 Sep 2026".
     *
     * Not nullable: a caller that has no date has no label to format, and a
     * `String?` return here forced every caller to invent a fallback — two of them
     * fell back to the raw ISO date, which is the very shape this label replaced.
     */
    fun dueDate(date: LocalDate): String =
        fillPattern(
            dueDatePattern,
            date.weekdayName(),
            date.dayLabel(),
            date.shortMonthName(),
            date.year.toString(),
        )

    /**
     * The date a task editor row shows: the same label the agenda list shows, with
     * the time appended when there is one.
     *
     * The editor used to print the raw ISO date ("2026-10-30") while the list showed
     * "Fri, 30 Oct 2026" — one date, two shapes, on the same phone.
     *
     * The time is [LocalTime.toString], whole: "14:30" when there are no seconds,
     * "14:30:05" when there are. Cutting the string at five characters used to
     * drop the seconds of a time that carried them.
     */
    fun dueDateWithTime(
        date: LocalDate,
        time: LocalTime?,
    ): String =
        if (time == null) {
            dueDate(date)
        } else {
            fillPattern(
                dueDateTimePattern,
                date.weekdayName(),
                date.dayLabel(),
                date.shortMonthName(),
                date.year.toString(),
                time.toString(),
            )
        }

    /** "05 Sep" — the day, and the month named in the app's language. */
    fun shortDate(date: LocalDate): String = fillPattern(shortDatePattern, date.dayLabel(), date.shortMonthName())

    /**
     * "05 Sep 2026" — a short date that says which year it is in.
     *
     * The year is missing from [shortDate] because the agenda's date column is a
     * list of dates inside one year, where repeating it would be noise. A
     * recurrence sentence is not inside a year: "starting 12 Nov 2026" bounds the
     * series, and a bound without its year is not a bound.
     */
    fun shortDateWithYear(date: LocalDate): String =
        fillPattern(shortDateYearPattern, date.dayLabel(), date.shortMonthName(), date.year.toString())

    /** "October 2026" — the title of a month, which is the one place a month is named. */
    fun monthYear(date: LocalDate): String = fillPattern(monthYearPattern, date.fullMonthName(), date.year.toString())

    /**
     * The name of a month, January being one.
     *
     * The recurrence sentence names a month ("Yearly on Dec 25") and the
     * recurrence picker offers the twelve of them as choices. Both read the
     * same names the dates are written with, so a month is named one way in
     * the app and not another way in the sentence about it.
     */
    fun monthName(month: Int): String = shortMonths[month - 1]

    /** Several dates on one row: "12 Oct, 17 Oct, 3 Nov". */
    fun dateList(dates: List<LocalDate>): String = dates.joinToString(listSeparator) { shortDate(it) }

    /** The weekday headers of a Monday-anchored grid: "Mon", "Tue", …, "Sun". */
    val weekdayHeaders: List<String> get() = shortWeekdays

    /**
     * The label of a due-date chip: "Today", "Tomorrow, 09:00", "05 Sep 2026".
     *
     * Returns `null` when [date] is `null` (no due date set).
     *
     * [currentDate] must be the current local date (passed in to avoid hardcoding `Clock` here —
     * pure functions must not call `Clock` directly). It is not called `today` because
     * [today] is the word the chip says, not the date it is measured against.
     */
    internal fun dueChip(
        date: LocalDate?,
        time: String?,
        currentDate: LocalDate,
    ): DueChipModel? {
        if (date == null) return null

        val datePart =
            when (date) {
                currentDate -> today
                currentDate.plus(1, DateTimeUnit.DAY) -> tomorrow
                currentDate.minus(1, DateTimeUnit.DAY) -> yesterday
                else -> shortDateWithYear(date)
            }

        val fullText = if (time.isNullOrBlank()) datePart else fillPattern(chipTimePattern, datePart, time)

        val state =
            when {
                date < currentDate -> DueVisualState.Overdue
                date == currentDate -> DueVisualState.Today
                else -> DueVisualState.Future
            }

        return DueChipModel(text = fullText, state = state)
    }

    // ─── The parts of a date ─────────────────────────────────────────────────────

    private fun LocalDate.weekdayName(): String = shortWeekdays[dayOfWeek.ordinal]

    private fun LocalDate.shortMonthName(): String = shortMonths[month.ordinal]

    private fun LocalDate.fullMonthName(): String = fullMonths[month.ordinal]

    /** The day, padded to two digits: "05", not "5". */
    private fun LocalDate.dayLabel(): String = day.toString().padStart(2, '0')
}

/**
 * The date labels of the language the app is in, read from the resource bundle.
 *
 * The names and the patterns come from the bundle, so they follow the resource
 * locale — the language the app itself is in — and not the month names of the
 * device's calendar.
 */
@Composable
fun rememberDateLabels(): DateLabels {
    val shortMonths = stringArrayResource(Res.array.month_short)
    val fullMonths = stringArrayResource(Res.array.month_full)
    val shortWeekdays = stringArrayResource(Res.array.weekday_short)
    val today = stringResource(Res.string.date_today)
    val tomorrow = stringResource(Res.string.date_tomorrow)
    val yesterday = stringResource(Res.string.date_yesterday)
    val dueDatePattern = stringResource(Res.string.date_pattern_due)
    val dueDateTimePattern = stringResource(Res.string.date_pattern_due_time)
    val shortDatePattern = stringResource(Res.string.date_pattern_short)
    val shortDateYearPattern = stringResource(Res.string.date_pattern_short_year)
    val monthYearPattern = stringResource(Res.string.date_pattern_month_year)
    val chipTimePattern = stringResource(Res.string.date_pattern_chip_time)
    val listSeparator = stringResource(Res.string.date_list_separator)
    return remember(
        shortMonths,
        fullMonths,
        shortWeekdays,
        today,
        tomorrow,
        yesterday,
        dueDatePattern,
        dueDateTimePattern,
        shortDatePattern,
        shortDateYearPattern,
        monthYearPattern,
        chipTimePattern,
        listSeparator,
    ) {
        DateLabels(
            shortMonths = shortMonths,
            fullMonths = fullMonths,
            shortWeekdays = shortWeekdays,
            today = today,
            tomorrow = tomorrow,
            yesterday = yesterday,
            dueDatePattern = dueDatePattern,
            dueDateTimePattern = dueDateTimePattern,
            shortDatePattern = shortDatePattern,
            shortDateYearPattern = shortDateYearPattern,
            monthYearPattern = monthYearPattern,
            chipTimePattern = chipTimePattern,
            listSeparator = listSeparator,
        )
    }
}

// ─── The composable shorthands ───────────────────────────────────────────────
//
// A screen that draws one date asks for the label and gets it; the words behind
// it are read from the bundle once, here.

/** The label of a task editor's due date, with its time when it has one. */
@Composable
fun localizedDueDateWithTime(
    date: LocalDate,
    time: LocalTime?,
): String = rememberDateLabels().dueDateWithTime(date, time)

/** Several dates on one row: "12 Oct, 17 Oct, 3 Nov". */
@Composable
fun localizedDateList(dates: ImmutableList<LocalDate>): String = rememberDateLabels().dateList(dates)

/** "30 Oct" — the day, and the month named in the app's language. */
@Composable
fun localizedShortDate(date: LocalDate): String = rememberDateLabels().shortDate(date)

/** "30 Oct 2026" — a short date that says which year it is in. */
@Composable
fun localizedShortDateWithYear(date: LocalDate): String = rememberDateLabels().shortDateWithYear(date)

/**
 * Fills a pattern's `%1$s`, `%2$s`, … slots with the parts of a date.
 *
 * The pattern is the resource's, and so is the order of the parts: a language
 * that writes its dates the other way round writes its own pattern rather than
 * having the order assumed for it.
 */
private val POSITIONAL_SLOT = Regex("""%(\d+)\$[sd]""")

private fun fillPattern(
    pattern: String,
    vararg args: String,
): String =
    POSITIONAL_SLOT.replace(pattern) { slot ->
        args.getOrElse(slot.groupValues[1].toInt() - 1) { "" }
    }
