package com.singularity.todo.feature.calendar.presentation.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.StatefulContent
import com.singularity.todo.feature.calendar.domain.logic.headerLabel
import com.singularity.todo.feature.calendar.domain.logic.supportedMonthOf
import com.singularity.todo.feature.calendar.domain.logic.toLocalDate
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.components.calendar.CalendarSelectionBar
import com.singularity.todo.feature.calendar.presentation.components.calendar.CalendarTopBar
import com.singularity.todo.feature.calendar.presentation.components.calendar.MINI_PANEL_WIDTH
import com.singularity.todo.feature.calendar.presentation.components.calendar.MiniCalendarPanel
import com.singularity.todo.feature.calendar.presentation.components.calendar.MonthGridView
import com.singularity.todo.feature.calendar.presentation.components.calendar.MonthPager
import com.singularity.todo.feature.calendar.presentation.components.calendar.TimeGridView
import com.singularity.todo.feature.calendar.presentation.components.calendar.rememberMonthPager
import kotlinx.datetime.LocalDate

/**
 * The width from which the mini calendar stands beside the calendar.
 *
 * Below it the panel has no room of its own: it covers the calendar instead,
 * and the bar above it stays reachable. Above it there is room for both, and
 * the panel is a column of the window rather than a layer over it.
 */
private val SIDE_PANEL_MIN_WIDTH = 768.dp

/**
 * Slot-API content composable for the Calendar screen.
 *
 * Exists separately from [CalendarScreen] so it can be used in @Preview
 * without Koin, by passing manually-constructed state and intents.
 *
 * @param state Current UI state.
 * @param onIntent Dispatch user intent to the ViewModel.
 * @param onTaskClick Called when a task chip is clicked — used by the caller
 *                    to handle navigation (e.g. via [CalendarUiEvent.NavigateToTask]).
 *
 * `today` is read from [state] rather than taken as a parameter. It used to be a
 * parameter with a system-clock default, so the screen passed one value and the state
 * carried another — two sources for one fact, and the screen's copy was the one no test
 * could set. The ViewModel computes it from an injected `Clock` and `TimeZoneProvider`,
 * so the state is already the right place to read it from.
 * @param pagerState Optional [PagerState] — hoist to control from outside (e.g.
 *   tests, custom navigation). When null, a default state is created internally. The
 *   calendar keeps the pager on the anchor's month either way: the window beside the
 *   pager says which month each of its pages holds, and the anchor is the month the
 *   pager is brought to.
 */
@Composable
fun CalendarContent(
    state: CalendarUiState,
    onIntent: (CalendarIntent) -> Unit,
    onTaskClick: (LocalDate) -> Unit = {},
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    pagerState: PagerState? = null,
) {
    Surface(modifier = modifier.fillMaxSize()) {
        StatefulContent(
            state =
                when (state) {
                    is CalendarUiState.Loaded -> {
                        com.singularity.todo.core.ui.components.ContentState
                            .Ready(state)
                    }

                    else -> {
                        com.singularity.todo.core.ui.components.ContentState.Loading
                    }
                },
            emptyTitle = "Calendar",
            modifier = Modifier.fillMaxSize(),
        ) { loadedState, contentModifier ->
            // Top bar derives its header label live from the current pager page —
            // this avoids a VM round-trip per swipe frame and ensures the label
            // updates instantly as the user drags, not just on settle.
            // The pager belongs here rather than inside the grid: the top bar's
            // label follows the page the user drags through, and that needs the
            // pager's current page. The window beside it says which month that
            // page holds — and it is the pager's own, so the page index means the
            // same month before and after the anchor changes.
            //
            // The pager's page is the *month view's* page: the month grid is the
            // only thing that holds the pager, so in the other views the pager is
            // not on screen and does not follow the anchor. Its page would then
            // name a month the calendar left behind — so outside the month view
            // the label comes from the state, which names the period the calendar
            // is actually on.
            val anchorYm =
                remember(loadedState.anchor) {
                    supportedMonthOf(loadedState.anchor)
                }
            val monthPager = rememberMonthPager(anchorYm, pagerState)
            val liveHeaderLabel = monthViewHeaderLabel(loadedState, monthPager)

            BoxWithConstraints(modifier = contentModifier.fillMaxSize()) {
                // The panel stands beside the calendar only where there is room
                // for both. Below the threshold it covers the grid instead, and
                // the bar above the grid stays reachable.
                val sidePanel = maxWidth >= SIDE_PANEL_MIN_WIDTH
                // Hidden while the days are being picked: two grids whose taps
                // mean different things — "open this day" and "pick this day" —
                // is a trap the user walks into without being told.
                val miniVisible = loadedState.isMiniCalendarOpen && !loadedState.isDateSelectionMode

                Row(modifier = Modifier.fillMaxSize()) {
                    CalendarMainColumn(
                        loadedState = loadedState,
                        onIntent = onIntent,
                        monthPager = monthPager,
                        headerLabelOverride = liveHeaderLabel,
                        onBack = onBack,
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        gridOverlay = {
                            if (!sidePanel) {
                                MiniCalendarOverlay(
                                    visible = miniVisible,
                                    loadedState = loadedState,
                                    onIntent = onIntent,
                                )
                            }
                        },
                    )

                    if (sidePanel) {
                        AnimatedVisibility(
                            visible = miniVisible,
                            enter = slideInHorizontally(initialOffsetX = { it }),
                            exit = slideOutHorizontally(targetOffsetX = { it }),
                        ) {
                            MiniCalendarPanel(
                                monthAnchor = loadedState.anchor,
                                selectedDate = loadedState.selectedDate,
                                today = loadedState.today,
                                onDateSelected = { date ->
                                    onIntent(CalendarIntent.DayClicked(date))
                                    onIntent(CalendarIntent.DismissMiniCalendar)
                                },
                                onClose = { onIntent(CalendarIntent.DismissMiniCalendar) },
                                modifier =
                                    Modifier
                                        .width(MINI_PANEL_WIDTH)
                                        .fillMaxHeight(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The bar's label for the month view, and `null` for every other view.
 *
 * The month view's label follows the page the user drags through: the pager is the
 * month view's own, and the label must not wait for the page to settle. The other
 * views have no pager on screen — it is not on screen, and it does not follow the
 * anchor — so their label is the state's own, which names the period the calendar
 * is on.
 */
private fun monthViewHeaderLabel(
    loadedState: CalendarUiState.Loaded,
    monthPager: MonthPager,
): String? {
    if (loadedState.viewMode != CalendarViewMode.MONTH) return null
    val month = monthPager.window.monthForPage(monthPager.state.currentPage) ?: return null
    return headerLabel(month.toLocalDate(), CalendarViewMode.MONTH)
}

/**
 * The calendar's column: the bar, the grid, and the bar that appears while
 * the days are being picked.
 *
 * The selection bar lives under the grid, not beside it: the grid is what the
 * user is picking in, and a bar that sits beside the grid is a bar that
 * covers a column of the days.
 */
@Composable
private fun CalendarMainColumn(
    loadedState: CalendarUiState.Loaded,
    onIntent: (CalendarIntent) -> Unit,
    monthPager: MonthPager,
    headerLabelOverride: String?,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    gridOverlay: @Composable BoxScope.() -> Unit = {},
) {
    Column(modifier = modifier) {
        CalendarTopBar(
            state = loadedState,
            today = loadedState.today,
            onIntent = onIntent,
            headerLabelOverride = headerLabelOverride,
            onBack = onBack,
        )

        // The grid takes the rest of the height, so the selection bar below
        // it has room. Without the weight the grid would take all of it and
        // the bar would be pushed off the screen.
        Box(modifier = Modifier.weight(1f)) {
            CalendarGrid(
                loadedState = loadedState,
                onIntent = onIntent,
                monthPager = monthPager,
            )
            gridOverlay()
        }

        if (loadedState.isDateSelectionMode) {
            CalendarSelectionBar(
                selectedCount = loadedState.selectedDates.size,
                onCreateTask = { onIntent(CalendarIntent.CreateTaskOnSelectedDates) },
                onCancel = { onIntent(CalendarIntent.ExitDateSelectionMode) },
            )
        }
    }
}

/**
 * The mini calendar over the grid, for a window too narrow for both.
 *
 * It covers the grid and leaves the bar above it alone, so the calendar is
 * still one tap away from being closed. The scrim is what says "this is a
 * layer over the calendar", and tapping it closes the panel.
 */
@Composable
private fun BoxScope.MiniCalendarOverlay(
    visible: Boolean,
    loadedState: CalendarUiState.Loaded,
    onIntent: (CalendarIntent) -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it }),
        exit = slideOutVertically(targetOffsetY = { it }),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .testTag(TestTags.CALENDAR_MINI_SCRIM)
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f))
                        .clickable(role = Role.Button) { onIntent(CalendarIntent.DismissMiniCalendar) },
            )
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .heightIn(max = maxHeight),
            ) {
                MiniCalendarPanel(
                    monthAnchor = loadedState.anchor,
                    selectedDate = loadedState.selectedDate,
                    today = loadedState.today,
                    onDateSelected = { date ->
                        onIntent(CalendarIntent.DayClicked(date))
                        onIntent(CalendarIntent.DismissMiniCalendar)
                    },
                    onClose = { onIntent(CalendarIntent.DismissMiniCalendar) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * The grid of the calendar — the month grid, or the time grid of a week.
 *
 * Its own composable so that [CalendarContent] stays inside the complexity
 * budget: the grid is a whole interaction, and inlining it pushed the screen
 * over.
 */
@Composable
private fun CalendarGrid(
    loadedState: CalendarUiState.Loaded,
    onIntent: (CalendarIntent) -> Unit,
    monthPager: MonthPager,
) {
    when (loadedState.viewMode) {
        CalendarViewMode.MONTH -> {
            MonthGridView(
                monthAnchor = loadedState.anchor,
                today = loadedState.today,
                selectedDate = loadedState.selectedDate,
                tasksByDate = loadedState.tasksByDate,
                onDayClick = { onIntent(CalendarIntent.DayClicked(it)) },
                onTaskClick = { task -> onIntent(CalendarIntent.TaskClicked(task.id)) },
                onMonthPageChanged = { month -> onIntent(CalendarIntent.MonthPageChanged(month)) },
                onEmptyCellLongPress = { date -> onIntent(CalendarIntent.EmptyCellLongPressed(date)) },
                selectedDates = loadedState.selectedDates,
                onDayLongPress = { date -> onIntent(CalendarIntent.EnterDateSelectionMode(date)) },
                modifier = Modifier.fillMaxSize(),
                pager = monthPager,
            )
        }

        CalendarViewMode.DAY,
        CalendarViewMode.FOUR_DAYS,
        CalendarViewMode.WEEK,
        -> {
            TimeGridView(
                dates = loadedState.visibleDates,
                tasksByDate = loadedState.tasksByDate,
                now = loadedState.now,
                selectedTaskId = loadedState.selectedTaskId,
                onTaskClick = { task -> onIntent(CalendarIntent.TaskClicked(task.id)) },
                onDayClick = { date -> onIntent(CalendarIntent.OpenDay(date)) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
