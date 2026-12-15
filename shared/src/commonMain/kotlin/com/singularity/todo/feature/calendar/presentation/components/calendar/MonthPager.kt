package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.singularity.todo.feature.calendar.domain.logic.MonthWindow
import com.singularity.todo.feature.calendar.domain.logic.YearMonth

/**
 * The month pager of the calendar grid: the pager's state and the window that says which
 * month each of its pages holds.
 *
 * ## Why the window is not the anchor
 *
 * The window is the pager's own state. The anchor — the month the calendar is *on* — says
 * nothing about what the pager's pages hold; the window says exactly that. When the
 * window followed the anchor, a single swipe changed the meaning of the page the user
 * had just reached: the effect that reads the settled page read it as the month the
 * user chose and, after the anchor moved, as the month after it. The calendar then
 * committed that month too, and the next one, and the next — the months walked away on
 * their own while the header showed a month nobody asked for.
 *
 * With the window held still, one swipe settles on one page, that page names one
 * month, and that month is the one the calendar commits. The window moves only when it
 * is re-anchored on purpose: when the user reaches the edge of its reach, or when the
 * calendar is sent to a month the window does not hold.
 */
@Stable
class MonthPager internal constructor(
    /** The pager's own state. */
    val state: PagerState,
    private val windowState: MutableState<MonthWindow>,
) {
    /** The months the pager's pages hold. */
    val window: MonthWindow
        get() = windowState.value

    /**
     * Re-anchors the window on [month]: the month moves to the middle of the window.
     *
     * The caller has to move the pager to the window's new page of [month] in the same
     * breath — the grid draws the month of the page it is on, and a window that moved
     * without the pager would show a different month for a frame.
     */
    internal fun recentreOn(month: YearMonth) {
        val next = window.centredOn(month)
        if (next != window) {
            windowState.value = next
        }
    }
}

/**
 * The month pager of the calendar grid.
 *
 * @param initialMonth The month the calendar opens on. It is the window's base — the
 month the window is built around — and not more than that: from here on the window
 moves only when it is re-anchored.
 * @param provided A pager state owned by the caller. When it is given, the caller owns
 the pager's position; the window still says which month each page holds.
 */
@Composable
fun rememberMonthPager(
    initialMonth: YearMonth,
    provided: PagerState? = null,
): MonthPager {
    val windowState = remember { mutableStateOf(MonthWindow(initialMonth)) }
    // The page count follows the window: the pager reads it on every measure, so it has
    // to be the current one and not the one the window had when the pager was made.
    val pageCount = rememberUpdatedState(windowState.value.pageCount)
    val initialPage = remember { windowState.value.pageForMonth(initialMonth) ?: 0 }
    val state = provided ?: rememberPagerState(initialPage = initialPage) { pageCount.value }
    return remember(state, windowState) { MonthPager(state, windowState) }
}
