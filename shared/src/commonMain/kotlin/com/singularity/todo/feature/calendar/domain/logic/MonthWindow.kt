package com.singularity.todo.feature.calendar.domain.logic

/**
 * The months a pager scrolls through: a stable mapping between a page index and a month.
 *
 * ## Why this is a value and not a pair of dates
 *
 * A pager's page index means nothing on its own: page 121 is a month only relative to
 * something. When that something is the anchor — the month the calendar is *on* — then
 * every commit moves the meaning under the pager's feet: the page the user has just
 * swiped to is one month before the commit and the month after it. The effect that
 * reads the settled page then reads it twice, and the calendar walks on by itself.
 *
 * A window gives the index a meaning that does not move: the window says which month
 * each of its pages holds, and the window holds still. The anchor and the window then
 * agree because the calendar keeps them in agreement, not because one is derived from
 * the other.
 *
 * ## Why the window holds still
 *
 * A window that moves is a window that changes what the page the user is looking at
 * holds. The page the user just swiped to said one month; the window moved; the same
 * page says another month, and the grid — and the header that names it — draw that
 * other month until the pager catches up. A moving window also changes the number of
 * pages, and a page the pager can no longer hold is a page the pager clamps away from
 * under the user's finger.
 *
 * So the window of the calendar's pager is the whole supported domain: the pages are
 * the months of 1900-01 … 2200-12, one for one, and the index means the same month
 * for as long as the calendar runs. The pager never has to catch up with its own
 * coordinates, because they do not move.
 *
 * The window is pure arithmetic: no Compose, no clock, no state of its own.
 */
data class MonthWindow(
    /** The month the window is built around. */
    val base: YearMonth,
    /** How many months the window reaches on each side of [base]. */
    val span: Int = DEFAULT_MONTH_SPAN,
) {
    init {
        require(span >= 0) { "span must not be negative: $span" }
    }

    /** The first month of the window, clamped to the supported domain. */
    val firstMonth: YearMonth
        get() = monthPageRange(base, span).first

    /** The last month of the window, clamped to the supported domain. */
    val lastMonth: YearMonth
        get() = monthPageRange(base, span).second

    /** The pages of the window — one per month. Always at least one. */
    val pageCount: Int
        get() = monthPageCount(base, span)

    /** The month a page holds, or null when the page is outside the window. */
    fun monthForPage(page: Int): YearMonth? = yearMonthForPage(base, page, span)

    /** The page a month sits on, or null when the month is outside the window. */
    fun pageForMonth(month: YearMonth): Int? = pageForYearMonth(base, month, span)

    /** Whether the window reaches [month]. */
    fun contains(month: YearMonth): Boolean = pageForMonth(month) != null

    companion object {
        /**
         * The window the calendar's pager scrolls through: every month the calendar
         * supports, 1900-01 … 2200-12.
         *
         * The base is the first month of the supported years and the reach covers the
         * rest of them, so the pages of the window are the months of the domain, one
         * for one. The window holds still for as long as the calendar runs: the index
         * of a page means the same month before and after the calendar commits one.
         */
        val SUPPORTED: MonthWindow =
            MonthWindow(SUPPORTED_FIRST_MONTH, SUPPORTED_MONTH_COUNT - 1)
    }
}
