package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import com.singularity.todo.feature.calendar.domain.logic.MonthWindow
import com.singularity.todo.feature.calendar.domain.logic.YearMonth

/**
 * The month pager of the calendar grid: the pager's state and the window that says which
 * month each of its pages holds.
 *
 * ## Why the window is not the anchor
 *
 * The window is the pager's own coordinate system. The anchor — the month the calendar
 * is *on* — says nothing about what the pager's pages hold; the window says exactly
 * that. When the window followed the anchor, a single swipe changed the meaning of the
 * page the user had just reached: the effect that reads the settled page read it as
 * the month the user chose and, after the anchor moved, as the month after it. The
 * calendar then committed that month too, and the next one, and the next — the months
 * walked away on their own while the header showed a month nobody asked for.
 *
 * ## Why the window does not move either
 *
 * The window holds still: its pages are the months of the supported years, one for
 * one, and a page index means the same month for as long as the calendar runs. A
 * window that moved would change what the page under the user's finger holds, and
 * would change the number of pages with it — and the page the pager can no longer
 * hold is a page the pager takes away from under the finger. The calendar reaches
 * every month of the domain by scrolling to the page that holds it, which is a move
 * of the pager, not a move of the window.
 */
@Stable
class MonthPager internal constructor(
    /** The pager's own state. */
    val state: PagerState,
) {
    /**
     * The months the pager's pages hold.
     *
     * The same window for every pager: the pages are the months of the supported
     * years, and their meaning does not change while the calendar runs.
     */
    val window: MonthWindow = MonthWindow.SUPPORTED
}

/**
 * The month pager of the calendar grid.
 *
 * @param initialMonth The month the calendar opens on. It is the page the pager opens
 * on — and not more than that: from here on the pager is moved by scrolling, and the
 * window beside it says which month each of its pages holds.
 * @param provided A pager state owned by the caller. When it is given, the caller owns
 * the pager's position; the window still says which month each page holds.
 */
@Composable
fun rememberMonthPager(
    initialMonth: YearMonth,
    provided: PagerState? = null,
): MonthPager {
    val window = MonthWindow.SUPPORTED
    val initialPage = remember(window, initialMonth) { window.pageForMonth(initialMonth) ?: 0 }
    // The page count follows the window: the pager reads it on every measure, so it has
    // to be the current one and not the one the window had when the pager was made.
    val state = provided ?: rememberPagerState(initialPage = initialPage) { window.pageCount }
    return remember(state) { MonthPager(state) }
}
