package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.singularity.todo.core.ui.LocalHaptic
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.rememberDateLabels
import com.singularity.todo.feature.calendar.domain.logic.YearMonth
import com.singularity.todo.feature.calendar.domain.logic.isoLocalDate
import com.singularity.todo.feature.calendar.domain.logic.monthGridDates
import com.singularity.todo.feature.calendar.domain.logic.supportedMonthOf
import com.singularity.todo.feature.calendar.domain.logic.toLocalDate
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.presentation.theme.LocalCalendarPalette
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

/**
 * The weekday headers' tag keys stay English in every locale.
 *
 * A Maestro flow addresses `calendar_weekday_mon`; the word the user reads is
 * the one their language writes. The two are separate on purpose: the label
 * is localized, the tag is an identity.
 */
private val WEEKDAY_TAG_KEYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/**
 * Swipeable month grid. Hosts a [HorizontalPager] of [MonthGridPage]s, one per
 * (YearMonth) page, indexed via [PagerState]. The initial page corresponds to
 * the anchor month; user swipes shift the page index and the committed month
 * is reported up to the caller via [onMonthPageChanged] (fired once per settled
 * page, for the month that page holds).
 *
 * Which month a page holds is said by the pager's window, not by the anchor — see
 * [MonthPager]. Long-range jumps are handled by the mini-calendar panel, which
 * dispatches [CalendarIntent.MonthPageChanged] directly; the effect below follows
 * the anchor there and scrolls the pager to the page that holds the month.
 *
 * @param monthAnchor Reference month — pager starts here. Recomputing this
 *   triggers [LaunchedEffect] to animate the pager to the matching page.
 * @param onEmptyCellLongPress Called when user long-presses an empty current-month cell.
 * @param selectedDates The days picked for one task, when the selection mode is on.
 * @param onDayLongPress Called when user long-presses a day that holds tasks — the
 *   gesture that enters the date-selection mode.
 * @param pager The pager and its window. When it is not given, the grid makes its own —
 *   a pager whose window holds every month the calendar supports.
 */
@Composable
fun MonthGridView(
    monthAnchor: LocalDate,
    today: LocalDate,
    selectedDate: LocalDate,
    tasksByDate: ImmutableMap<LocalDate, ImmutableList<CalendarTaskUi>>,
    onDayClick: (LocalDate) -> Unit,
    onTaskClick: (CalendarTaskUi) -> Unit,
    onMonthPageChanged: (YearMonth) -> Unit,
    onEmptyCellLongPress: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    pager: MonthPager? = null,
    selectedDates: ImmutableSet<LocalDate> = persistentSetOf(),
    onDayLongPress: (LocalDate) -> Unit = {},
) {
    val palette = LocalCalendarPalette.current
    // The window says which month each page holds, and it does not follow the anchor:
    // a page index means the same month before and after the anchor changes. See
    // [MonthPager] for why that matters.
    val monthPager = pager ?: rememberMonthPager(supportedMonthOf(monthAnchor))
    val state = monthPager.state
    val window = monthPager.window
    // The weekday the user reads is the one their language writes; the tag a
    // flow addresses stays the English key (see [WEEKDAY_TAG_KEYS]).
    val weekdayLabels = rememberDateLabels().weekdayHeaders

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .testTag(TestTags.CALENDAR_MONTH_GRID)
                .background(palette.background),
    ) {
        // Fixed weekday header — does not scroll with pages.
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
        ) {
            weekdayLabels.forEachIndexed { index, label ->
                Text(
                    text = label,
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier =
                        Modifier
                            .weight(1f)
                            .padding(start = 12.dp)
                            .testTag(TestTags.calendarWeekdayHeader(WEEKDAY_TAG_KEYS[index])),
                )
            }
        }

        HorizontalPager(
            state = state,
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val pageYearMonth = window.monthForPage(page)
            if (pageYearMonth != null) {
                MonthGridPage(
                    pageAnchor = pageYearMonth.toLocalDate(),
                    today = today,
                    selectedDate = selectedDate,
                    tasksByDate = tasksByDate,
                    onDayClick = onDayClick,
                    onTaskClick = onTaskClick,
                    onEmptyCellLongPress = onEmptyCellLongPress,
                    selectedDates = selectedDates,
                    onDayLongPress = onDayLongPress,
                )
            }
        }
    }

    MonthGridPagerEffects(
        monthAnchor = monthAnchor,
        monthPager = monthPager,
        onMonthPageChanged = onMonthPageChanged,
    )
}

/**
 * The two movements of the month pager: the month a settled page holds, and the page
 * the anchor's month holds.
 *
 * They live together because they share one piece of state — the month the calendar
 * has committed — and because they are two halves of one rule: a swipe commits the
 * month of the page it settled on, and the anchor moves the pager to the month the
 * calendar is on.
 */
@Composable
private fun MonthGridPagerEffects(
    monthAnchor: LocalDate,
    monthPager: MonthPager,
    onMonthPageChanged: (YearMonth) -> Unit,
) {
    val state = monthPager.state
    val window = monthPager.window

    // The month the calendar has committed. The pager opens on the anchor's month, so
    // that is what it starts with: the page the pager settles on first is the month the
    // calendar is already on, and a month the calendar is already on is not news.
    var committedMonth by remember { mutableStateOf<YearMonth?>(supportedMonthOf(monthAnchor)) }

    // The page the pager was on when the month view opened. The month view opens on
    // the anchor's month, so this page is the anchor's page — unless an earlier month
    // view left the pager on another one, which is the page the pager is on when the
    // calendar comes back to the month view.
    val openedOnPage = remember { state.currentPage }

    // Whether the page the month view opened on has been seen. It is not a commit:
    // the calendar opens the month view on the anchor's month, and a page that is not
    // that page is a page the calendar was never asked to show — the page an earlier
    // month view left the pager on. The calendar does not commit what it did not ask
    // for; the pager is brought to the anchor's month below, and that month is the
    // one the month view shows.
    var openedPageSeen by remember { mutableStateOf(false) }

    // Settled-page → commit. The window holds still, so the page the pager settled on
    // holds the same month before and after the calendar moves: one swipe is one
    // month, and the month is the one the page holds.
    LaunchedEffect(state.settledPage) {
        val settledMonth = window.monthForPage(state.settledPage) ?: return@LaunchedEffect
        if (!openedPageSeen) {
            openedPageSeen = true
            if (state.settledPage == openedOnPage) {
                return@LaunchedEffect
            }
        }
        if (settledMonth != committedMonth) {
            committedMonth = settledMonth
            onMonthPageChanged(settledMonth)
        }
    }

    // The anchor the calendar was sent to. The pager follows it to the page that holds
    // the month — a move of the pager, not of the window, so the page the user is
    // looking at keeps holding the month it held.
    LaunchedEffect(monthAnchor) {
        val targetMonth = supportedMonthOf(monthAnchor)
        // The anchor is the month the calendar is on, and the calendar gets there by
        // committing it — so the anchor *is* the committed month. Marking it here keeps
        // the pager's move to that month from reporting it a second time: the move
        // settles on a page, and a page that settles on the month the calendar was
        // already sent to has nothing new to say.
        committedMonth = targetMonth
        val targetPage = window.pageForMonth(targetMonth) ?: return@LaunchedEffect
        if (targetPage == state.currentPage) return@LaunchedEffect
        if (targetPage == state.currentPage + 1 || targetPage == state.currentPage - 1) {
            state.animateScrollToPage(targetPage)
        } else {
            state.scrollToPage(targetPage)
        }
    }
}

/**
 * Single 6×7 month grid (Mon-anchored). Pure content — no pager state.
 * Extracted so [HorizontalPager] can host it as one page.
 */
@Composable
private fun MonthGridPage(
    pageAnchor: LocalDate,
    today: LocalDate,
    selectedDate: LocalDate,
    tasksByDate: ImmutableMap<LocalDate, ImmutableList<CalendarTaskUi>>,
    onDayClick: (LocalDate) -> Unit,
    onTaskClick: (CalendarTaskUi) -> Unit,
    onEmptyCellLongPress: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    selectedDates: ImmutableSet<LocalDate> = persistentSetOf(),
    onDayLongPress: (LocalDate) -> Unit = {},
) {
    val palette = LocalCalendarPalette.current
    val gridDates = remember(pageAnchor) { monthGridDates(pageAnchor) }
    val weeks = gridDates.chunked(7)

    Column(modifier = modifier.fillMaxSize()) {
        weeks.forEach { week ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
            ) {
                week.forEach { date ->
                    MonthDayCell(
                        date = date,
                        isCurrentMonth = date.month == pageAnchor.month,
                        isToday = date == today,
                        isSelected = date == selectedDate,
                        isDateSelected = date in selectedDates,
                        tasks = tasksByDate[date] ?: persistentListOf(),
                        onClick = { onDayClick(date) },
                        onTaskClick = onTaskClick,
                        onEmptyCellLongPress = onEmptyCellLongPress,
                        onDayLongPress = onDayLongPress,
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongMethod")
@Composable
private fun MonthDayCell(
    date: LocalDate,
    isCurrentMonth: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    isDateSelected: Boolean,
    tasks: ImmutableList<CalendarTaskUi>,
    onClick: () -> Unit,
    onTaskClick: (CalendarTaskUi) -> Unit,
    onEmptyCellLongPress: (LocalDate) -> Unit,
    onDayLongPress: (LocalDate) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalCalendarPalette.current
    val haptic = LocalHaptic.current
    val scope = rememberCoroutineScope()
    val visibleTasks = remember(tasks) { tasks.take(3) }
    val overflow = tasks.size - visibleTasks.size
    val dayNumberColor =
        when {
            isSelected -> palette.accent
            isCurrentMonth -> palette.textPrimary
            else -> palette.textMuted
        }
    val hasNoTasks = tasks.isEmpty() && isCurrentMonth

    Box(
        modifier =
            modifier
                .testTag(
                    TestTags.calendarDay(isoLocalDate(date)),
                ).border(width = 0.5.dp, color = palette.divider)
                .let { box ->
                    when {
                        isDateSelected -> {
                            box.background(palette.accent.copy(alpha = 0.25f))
                        }

                        // The selected day was painted in `palette.surface`
                        // against a grid in `palette.background` — two names
                        // for one colour under the shipped Material theme, so
                        // the selected day was invisible. The selection is now
                        // an outline and a tint of the accent: a shape, not a
                        // near-identical fill, so it reads in both themes.
                        isSelected -> {
                            box
                                .background(palette.accent.copy(alpha = 0.14f))
                                .border(width = 1.5.dp, color = palette.accent)
                        }

                        else -> {
                            box
                        }
                    }
                }.combinedClickable(
                    role = Role.Button,
                    onClick = {
                        scope.launch { haptic.perform() }
                        onClick()
                    },
                    onLongClick = {
                        scope.launch { haptic.perform() }
                        if (hasNoTasks) onEmptyCellLongPress(date) else onDayLongPress(date)
                    },
                ).padding(6.dp),
    ) {
        Column {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isToday) {
                    Box(
                        modifier =
                            Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(palette.todayBadge),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "${date.day}",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    Text(
                        text = "${date.day}",
                        color = dayNumberColor,
                        fontSize = 13.sp,
                        fontWeight = if (isCurrentMonth) FontWeight.Medium else FontWeight.Normal,
                    )
                }
                if (tasks.isNotEmpty()) {
                    Box(
                        modifier =
                            Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(palette.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tasks.size.toString(),
                            color = Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                visibleTasks.forEach { task ->
                    TaskChip(
                        task = task,
                        onClick = { onTaskClick(task) },
                        compact = true,
                    )
                }
                if (overflow > 0) {
                    // Opens the day rather than expanding in place: a cell is three tasks
                    // tall by design, so there is no room to grow, and the day
                    // view is where the full list already lives.
                    MoreTasksLabel(count = overflow, onClick = onClick)
                }
            }
        }
    }
}
