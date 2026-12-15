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
 * each of its pages holds, and the window moves only when it is re-anchored on purpose
 * (see [centredOn]). The anchor and the window then agree because the calendar keeps
 * them in agreement, not because one is derived from the other.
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

    /**
     * Whether [month] sits at the edge of the window — the page a swipe cannot leave
     * from. The window is re-anchored there, so the next swipe has room.
     */
    fun isAtEdge(month: YearMonth): Boolean = month == firstMonth || month == lastMonth

    /**
     * The same window, built around [month] instead of [base].
     *
     * This is the re-anchor: the month moves to the middle of the window, and with it
     * the page that holds it. A caller that re-anchors a pager has to move the pager
     * to the new page of the month it is showing, or the grid and the header disagree
     * for a frame.
     */
    fun centredOn(month: YearMonth): MonthWindow = MonthWindow(month, span)
}
