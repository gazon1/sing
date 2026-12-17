package com.singularity.todo.feature.calendar.domain.logic

import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.Month
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/*
 * Pure date arithmetic for the Calendar screen.
 * All functions are side-effect free and fully unit-testable.
 */

/**
 * The ISO local date of [date] — `2026-10-15`.
 *
 * The calendar's test tags name a day by its date, so every tag that names one
 * has to spell the date the same way. The spelling is a contract with the
 * Maestro flows, not a property of the date type, which is why it is spelled
 * out here rather than inherited from `LocalDate.toString()`.
 *
 * The spelling itself lives in `core/ui`, where every month-shaped picker can
 * reach it; this function stays as the calendar's public name for it.
 */
fun isoLocalDate(date: LocalDate): String =
    com.singularity.todo.core.ui.components
        .isoLocalDate(date)

/**
 * Returns the full 6-week grid for a month view, including trailing days from
 * adjacent months (Mon-anchored), starting from the Monday before the 1st of
 * the month (or on the 1st itself if it is a Monday).
 *
 * The grid itself lives in `core/ui` — every month-shaped picker needs it, and a
 * sheet in the shared layer cannot reach into a feature. This function stays as
 * the calendar's public name for it, so neither the calendar's callers nor its
 * tests have to know where the arithmetic is.
 */
fun monthGridDates(anyDateInMonth: LocalDate): List<LocalDate> =
    com.singularity.todo.core.ui.components.sheet
        .monthGridDates(anyDateInMonth)

/** Returns the visible date range for the given [viewMode] and [anchor] date. */
fun visibleRange(
    anchor: LocalDate,
    viewMode: CalendarViewMode,
): List<LocalDate> =
    when (viewMode) {
        CalendarViewMode.DAY -> {
            listOf(anchor)
        }

        CalendarViewMode.FOUR_DAYS -> {
            (0..3).map { anchor.plus(it, DateTimeUnit.DAY) }
        }

        CalendarViewMode.WEEK -> {
            val weekStart = anchor.minus(anchor.dayOfWeek.ordinal, DateTimeUnit.DAY)
            (0..6).map { weekStart.plus(it, DateTimeUnit.DAY) }
        }

        CalendarViewMode.MONTH -> {
            monthGridDates(anchor)
        }
    }

/** Advances [date] by one step in the given [viewMode]. */
fun goNext(
    date: LocalDate,
    viewMode: CalendarViewMode,
): LocalDate =
    when (viewMode) {
        CalendarViewMode.DAY -> {
            date.plus(1, DateTimeUnit.DAY)
        }

        CalendarViewMode.FOUR_DAYS -> {
            date.plus(4, DateTimeUnit.DAY)
        }

        CalendarViewMode.WEEK -> {
            date.plus(7, DateTimeUnit.DAY)
        }

        CalendarViewMode.MONTH -> {
            goNextMonth(date)
        }
    }

/** Rewinds [date] by one step in the given [viewMode]. */
fun goPrevious(
    date: LocalDate,
    viewMode: CalendarViewMode,
): LocalDate =
    when (viewMode) {
        CalendarViewMode.DAY -> {
            date.minus(1, DateTimeUnit.DAY)
        }

        CalendarViewMode.FOUR_DAYS -> {
            date.minus(4, DateTimeUnit.DAY)
        }

        CalendarViewMode.WEEK -> {
            date.minus(7, DateTimeUnit.DAY)
        }

        CalendarViewMode.MONTH -> {
            goPreviousMonth(date)
        }
    }

/**
 * Returns a display label for the given [anchor] and [viewMode].
 * Examples: "September 2026", "Sep 16 – 19, 2026", "September 16, 2026".
 */
fun headerLabel(
    anchor: LocalDate,
    viewMode: CalendarViewMode,
): String {
    val range = visibleRange(anchor, viewMode)
    return when (viewMode) {
        CalendarViewMode.MONTH -> {
            "${anchor.month.displayName()} ${anchor.year}"
        }

        CalendarViewMode.DAY -> {
            "${anchor.month.displayName()} ${anchor.day}, ${anchor.year}"
        }

        else -> {
            val start = range.first()
            val end = range.last()
            if (start.month == end.month) {
                "${start.month.displayName()} ${start.day} – ${end.day}, ${end.year}"
            } else {
                "${start.month.displayName()} ${start.day} – ${end.month.displayName()} ${end.day}, ${end.year}"
            }
        }
    }
}

/** Returns the first day of the month containing [date]. */
fun firstDayOfMonth(date: LocalDate): LocalDate = LocalDate(date.year, date.month, 1)

/** Returns the last day of the month containing [date]. */
fun lastDayOfMonth(date: LocalDate): LocalDate {
    val nextMonthOrdinal = date.month.ordinal + 1
    val nextMonthYear = if (nextMonthOrdinal == 12) date.year + 1 else date.year
    val nextMonth = if (nextMonthOrdinal == 12) Month.JANUARY else Month.entries[nextMonthOrdinal]
    return LocalDate(nextMonthYear, nextMonth, 1).minus(1, DateTimeUnit.DAY)
}

/** English month name capitalised: "september" → "September". */
fun Month.displayName(): String = name.lowercase().replaceFirstChar { it.uppercase() }

/**
 * Represents a year+month pair without a specific day. Used as the page identity
 * for [androidx.compose.foundation.pager.HorizontalPager] in month-view.
 */
data class YearMonth(val year: Int, val month: Month) {
    init {
        require(year in YEAR_MIN..YEAR_MAX) { "year=$year out of range [$YEAR_MIN, $YEAR_MAX]" }
    }

    /**
     * Absolute month index — the unit every month arithmetic in the calendar
     * counts in, so a month is one number and two months are one number apart.
     */
    val monthIndex: Int get() = year * MONTHS_PER_YEAR + month.ordinal

    companion object {
        const val YEAR_MIN: Int = 1900
        const val YEAR_MAX: Int = 2200
        const val MONTHS_PER_YEAR: Int = 12
    }
}

/** The first month the calendar supports — January 1900. */
val SUPPORTED_FIRST_MONTH: YearMonth = YearMonth(YearMonth.YEAR_MIN, Month.JANUARY)

/** The last month the calendar supports — December 2200. */
val SUPPORTED_LAST_MONTH: YearMonth = YearMonth(YearMonth.YEAR_MAX, Month.DECEMBER)

/**
 * How many months the month pager reaches on each side of its base.
 *
 * Ten years: enough to walk the calendar back and forth without the pager holding
 * the whole domain, and short enough that a page index stays a small number.
 */
const val DEFAULT_MONTH_SPAN: Int = 120

/**
 * How many months the supported years hold: 1900-01 … 2200-12.
 *
 * This is the number of pages the calendar's pager scrolls through: the pages of a
 * pager that reaches the whole domain are the months of the domain, one for one.
 */
val SUPPORTED_MONTH_COUNT: Int =
    SUPPORTED_LAST_MONTH.monthIndex - SUPPORTED_FIRST_MONTH.monthIndex + 1

/** Converts a [LocalDate] to a [YearMonth] (1st-day-normalised). */
fun LocalDate.toYearMonth(): YearMonth = YearMonth(year, month)

/** Converts a [YearMonth] to the 1st-day [LocalDate] of that month. */
fun YearMonth.toLocalDate(): LocalDate = LocalDate(year, month, 1)

/**
 * The month [date] falls in, moved to the nearest month the calendar supports.
 *
 * The calendar shows months it supports and nothing else, and a date outside the
 * supported years has no month of its own to show — so it is given the nearest
 * month that exists: January 2201 becomes December 2200, December 1899 becomes
 * January 1900.
 *
 * The month is found by its absolute index, so the move from one year to the next
 * is one step and not a special case of the twelfth month.
 */
fun supportedMonthOf(date: LocalDate): YearMonth {
    val index = date.year.toLong() * YearMonth.MONTHS_PER_YEAR + date.month.ordinal
    val first = SUPPORTED_FIRST_MONTH.monthIndex.toLong()
    val last = SUPPORTED_LAST_MONTH.monthIndex.toLong()
    return monthIndexToYearMonth(index.coerceIn(first, last).toInt())
}

/**
 * [date] as the anchor of a month view: the date itself when its month is one the
 * calendar supports, the first day of the nearest supported month when it is not.
 *
 * A month view shows a month, so its anchor is a month of the supported domain —
 * an anchor from outside it would leave the grid, the pager and the header naming
 * three different months.
 */
fun supportedMonthAnchor(date: LocalDate): LocalDate =
    if (date.year in YearMonth.YEAR_MIN..YearMonth.YEAR_MAX) {
        date
    } else {
        supportedMonthOf(date).toLocalDate()
    }

/**
 * The month after the month of [date].
 *
 * The last month the calendar supports has no month after it, so "next" there is
 * the month itself: the step goes nowhere, and the calendar stays where it is.
 *
 * Every other month moves on by exactly one — the same step the pager makes when
 * the user swipes to the next page.
 */
fun goNextMonth(date: LocalDate): LocalDate {
    val current = supportedMonthOf(date)
    if (current.monthIndex >= SUPPORTED_LAST_MONTH.monthIndex) {
        return date
    }
    return monthIndexToYearMonth(current.monthIndex + 1).toLocalDate()
}

/**
 * The month before the month of [date].
 *
 * The first month the calendar supports has no month before it, so "previous"
 * there is the month itself: the step goes nowhere, and the calendar stays where
 * it is.
 */
fun goPreviousMonth(date: LocalDate): LocalDate {
    val current = supportedMonthOf(date)
    if (current.monthIndex <= SUPPORTED_FIRST_MONTH.monthIndex) {
        return date
    }
    return monthIndexToYearMonth(current.monthIndex - 1).toLocalDate()
}

/**
 * Returns the inclusive (min, max) [YearMonth] range supported by the swipeable month
 * pager. Range is `[anchor - span months, anchor + span months]`, clamped to the
 * supported domain [SUPPORTED_FIRST_MONTH]…[SUPPORTED_LAST_MONTH].
 *
 * Default [span] = 120 ⇒ ±120 months (±10 years) of swipeable history.
 *
 * Near a domain edge the range is short on the missing side: the pager offers fewer
 * pages rather than pages that would map to a month outside the supported domain.
 *
 * The contract of [span]:
 *
 * - it is never negative — a negative span would invert the range and hand the
 *   pager a page count that counts backwards;
 * - the arithmetic around the anchor runs in [Long], so an [Int] span near its limit
 *   cannot overflow into a month outside the supported domain;
 * - the ends of the range are clamped to the supported domain *before* they are turned
 *   into months, so every month this function returns is one the calendar can show.
 *
 * Every other function of the pager's arithmetic goes through this one, so the range
 * has exactly one policy.
 */
fun monthPageRange(
    anchor: YearMonth,
    span: Int = DEFAULT_MONTH_SPAN,
): Pair<YearMonth, YearMonth> {
    require(span >= 0) { "span must not be negative: $span" }
    val first = SUPPORTED_FIRST_MONTH.monthIndex.toLong()
    val last = SUPPORTED_LAST_MONTH.monthIndex.toLong()
    val centre = anchor.monthIndex.toLong()
    val totalMin = (centre - span.toLong()).coerceIn(first, last)
    val totalMax = (centre + span.toLong()).coerceIn(first, last)
    return monthIndexToYearMonth(totalMin.toInt()) to monthIndexToYearMonth(totalMax.toInt())
}

/**
 * The number of pages the month pager has for [anchor] — the size of the clamped
 * [monthPageRange]. The pager's pages are the range's months in order.
 */
fun monthPageCount(
    anchor: YearMonth,
    span: Int = DEFAULT_MONTH_SPAN,
): Int {
    val (start, end) = monthPageRange(anchor, span)
    return end.monthIndex - start.monthIndex + 1
}

/**
 * Maps a [page] (0..[pageCount]-1) of the swipeable month pager to its [YearMonth].
 *
 * Page 0 is the first month of [monthPageRange], so the pages are the range's months
 * in order and no two pages share a month. For an anchor well inside the supported
 * domain the range starts [span] months earlier, which puts the anchor's own month
 * on page [span].
 *
 * Returns null for a page outside the range: the pager never exposes such a page, and
 * a month outside the supported domain is not a month the calendar can show.
 */
fun yearMonthForPage(
    anchor: YearMonth,
    page: Int,
    span: Int = DEFAULT_MONTH_SPAN,
): YearMonth? {
    val (start, end) = monthPageRange(anchor, span)
    val totalMonths = start.monthIndex.toLong() + page.toLong()
    val last = end.monthIndex.toLong()
    return if (totalMonths in start.monthIndex.toLong()..last) monthIndexToYearMonth(totalMonths.toInt()) else null
}

/**
 * Inverse of [yearMonthForPage]: returns the pager page index for a [YearMonth].
 * Returns null if [target] is outside the window of [monthPageRange] — caller must
 * either expand the range or refuse the jump.
 */
fun pageForYearMonth(
    anchor: YearMonth,
    target: YearMonth,
    span: Int = DEFAULT_MONTH_SPAN,
): Int? {
    val (start, end) = monthPageRange(anchor, span)
    val page = target.monthIndex.toLong() - start.monthIndex.toLong()
    val last = (end.monthIndex - start.monthIndex).toLong()
    return if (page in 0..last) page.toInt() else null
}

/** Converts an absolute month index (months since year 0) to a [YearMonth]. */
private fun monthIndexToYearMonth(totalMonths: Int): YearMonth {
    val year = totalMonths / YearMonth.MONTHS_PER_YEAR
    val monthOrdinal = totalMonths - year * YearMonth.MONTHS_PER_YEAR
    val month = Month.entries[monthOrdinal]
    return YearMonth(year, month)
}
