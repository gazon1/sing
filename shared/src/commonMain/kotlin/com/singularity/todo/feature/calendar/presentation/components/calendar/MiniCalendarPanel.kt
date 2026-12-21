package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.TouchTarget
import com.singularity.todo.feature.calendar.domain.logic.displayName
import com.singularity.todo.feature.calendar.domain.logic.isoLocalDate
import com.singularity.todo.feature.calendar.domain.logic.monthGridDates
import com.singularity.todo.feature.calendar.presentation.theme.LocalCalendarPalette
import kotlinx.datetime.LocalDate

/**
 * The mini calendar: a month grid for navigation.
 *
 * The panel is drawn by its caller — as a side panel on a wide window, as a
 * bottom sheet over the calendar on a narrow one — and it only fills the width
 * it is given. It used to apply `width(340.dp)` itself, which on a 360 dp
 * window left the calendar a 20 dp sliver and pushed the panel past the edge.
 *
 * The grid is seven columns of at least [TouchTarget.MinSize]: every cell is
 * that wide and at least that tall, so a date is a 48 dp target and no cell
 * overlaps its neighbour. The columns divide the width of the matrix, so a
 * panel with room to spare stretches them and the grid fills the panel
 * instead of hugging its left edge.
 *
 * Seven of them need 336 dp, and that is the width the matrix keeps even when
 * the panel is narrower. A window narrower than that cannot show seven
 * full-size columns at once, and the answer is not smaller dates: the matrix
 * — the weekday labels and the date grid together — is wider than the panel
 * and scrolls sideways. The labels are inside the same scrolling column, so a
 * label always stands over the date it names.
 *
 * The height is the same story. Six weeks of dates, the weekday labels and
 * the header want about 450 dp, and a window with less than that — a phone in
 * landscape, a split screen — cannot show all of it at once. The panel takes
 * the height its caller gives it, the dates are the part that gives way, and
 * they scroll up and down inside it: the header and the close control stay
 * where they are, and the last week of the month is as reachable as the first.
 */
@Composable
fun MiniCalendarPanel(
    monthAnchor: LocalDate,
    selectedDate: LocalDate,
    today: LocalDate,
    onDateSelected: (LocalDate) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalCalendarPalette.current
    val horizontalScrollState = rememberScrollState()

    BoxWithConstraints(
        modifier =
            modifier
                .testTag(TestTags.CALENDAR_MINI_PANEL)
                .background(palette.background),
    ) {
        // The width the matrix needs: seven columns of a full-size target. A
        // panel narrower than that scrolls the matrix instead of making the
        // dates smaller than a finger.
        val matrixWidth =
            MINI_MATRIX_MIN_WIDTH.coerceAtLeast(maxWidth - MINI_PANEL_PADDING * 2f)
        // A panel with no height to give (an unbounded parent) has nothing to
        // scroll inside, and the dates take the room they need.
        val heightIsBounded = maxHeight != Dp.Infinity

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MINI_PANEL_PADDING, vertical = MINI_PANEL_V_PADDING),
        ) {
            MiniCalendarHeader(monthAnchor = monthAnchor, onClose = onClose)

            Spacer(Modifier.height(MINI_HEADER_GAP))

            MiniCalendarMatrix(
                monthAnchor = monthAnchor,
                today = today,
                selectedDate = selectedDate,
                onDateSelected = onDateSelected,
                matrixWidth = matrixWidth,
                horizontalScrollState = horizontalScrollState,
                heightIsBounded = heightIsBounded,
                // The dates get the height the header left them and scroll
                // inside it. `fill = false` keeps the panel from stretching
                // to the bottom of a tall window: a panel with room to spare
                // hugs its six weeks, a panel without it scrolls them.
                modifier =
                    if (heightIsBounded) {
                        Modifier.weight(1f, fill = false)
                    } else {
                        Modifier
                    },
            )

            // The filter rows that used to sit here (Project / Tags / Priority / Tasks /
            // Status) were removed rather than wired: there is no CalendarFilterPanel, no
            // filter state on CalendarViewModel and no filtering anywhere in the query, so
            // every one of them was a rendered control that did nothing. A visible absence
            // is recoverable; a dead affordance teaches the user the feature exists.
            // See ADR 2026-09-30-dead-affordances-removed.
        }
    }
}

/** The month name and the close control. */
@Composable
private fun MiniCalendarHeader(
    monthAnchor: LocalDate,
    onClose: () -> Unit,
) {
    val palette = LocalCalendarPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${monthAnchor.month.displayName()} ${monthAnchor.year}",
            color = palette.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold,
        )
        // The glyph is 20 dp; the box around it is the 48 dp target. A
        // 20 dp target is what the panel used to offer, and the close
        // control is the one a user has to hit to get the panel out of
        // the way.
        Box(
            modifier =
                Modifier
                    .size(TouchTarget.MinSize)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { onClose() }
                    .testTag(TestTags.CALENDAR_MINI_CLOSE),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Close",
                tint = palette.textSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * The matrix: the weekday labels and the date grid in one scrolling column,
 * so a label stands over its date at every scroll position.
 */
@Composable
private fun MiniCalendarMatrix(
    monthAnchor: LocalDate,
    today: LocalDate,
    selectedDate: LocalDate,
    onDateSelected: (LocalDate) -> Unit,
    matrixWidth: Dp,
    horizontalScrollState: ScrollState,
    heightIsBounded: Boolean,
    modifier: Modifier = Modifier,
) {
    val palette = LocalCalendarPalette.current
    val weekdayLabels = listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")
    val gridDates = remember(monthAnchor) { monthGridDates(monthAnchor) }
    val verticalScrollState = rememberScrollState()
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalScroll(horizontalScrollState)
                .testTag(TestTags.CALENDAR_MINI_SCROLL),
    ) {
        Column(modifier = Modifier.width(matrixWidth)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                weekdayLabels.forEach { label ->
                    Text(
                        text = label,
                        color = palette.textMuted,
                        fontSize = 12.sp,
                        modifier =
                            Modifier
                                .weight(1f)
                                .testTag(TestTags.calendarMiniWeekday(label)),
                        textAlign = TextAlign.Center,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // The weeks are the part of the panel that gives way. When the
            // panel has less height than the six weeks need, this column is
            // the viewport: it takes the height the header left, and the
            // weeks inside it scroll up and down under the weekday labels.
            // With no height to give (an unbounded parent) there is nothing
            // to scroll and the weeks take the room they need.
            Column(
                modifier =
                    if (heightIsBounded) {
                        Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(verticalScrollState)
                    } else {
                        Modifier
                    },
            ) {
                gridDates.chunked(7).forEach { week ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                    ) {
                        week.forEach { date ->
                            MiniDateCell(
                                date = date,
                                isCurrentMonth = date.month == monthAnchor.month,
                                isToday = date == today,
                                isSelected = date == selectedDate,
                                onClick = { onDateSelected(date) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniDateCell(
    date: LocalDate,
    isCurrentMonth: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalCalendarPalette.current

    Box(
        modifier =
            modifier
                .heightIn(min = TouchTarget.MinSize)
                .testTag(TestTags.calendarMiniDay(isoLocalDate(date)))
                .clickable(role = Role.Button) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .padding(horizontal = 1.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isSelected -> palette.accent
                            isToday -> palette.accent.copy(alpha = 0.25f)
                            else -> Color.Transparent
                        },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "${date.day}",
                    color =
                        when {
                            isSelected -> Color.White
                            !isCurrentMonth -> palette.textMuted
                            else -> palette.textPrimary
                        },
                    fontSize = 14.sp,
                    fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                )
                // Show month abbreviation on the 1st of each month
                if (date.day == 1) {
                    Text(
                        text = date.month.displayName().take(3),
                        color = palette.textMuted,
                        fontSize = 9.sp,
                    )
                }
            }
        }
    }
}

/**
 * The panel's inner padding.
 *
 * It is what makes a 48 dp cell fit: seven cells and the padding around them
 * are the panel's whole width, and the panel is sized from that.
 */
internal val MINI_PANEL_PADDING = 12.dp

/**
 * The panel's inner padding above and below.
 *
 * It is part of the height budget: a panel in a short window gives this
 * padding and the header back to the dates, so the six weeks get what is
 * left.
 */
internal val MINI_PANEL_V_PADDING = 16.dp

/**
 * The gap between the header and the weekday labels.
 */
private val MINI_HEADER_GAP = 16.dp

/**
 * The width the matrix never goes below: seven columns of a full-size
 * target. A panel narrower than that scrolls the matrix rather than squeeze
 * the targets; a panel wider than that divides the extra room between the
 * seven columns.
 */
internal val MINI_MATRIX_MIN_WIDTH = TouchTarget.MinSize * 7f

/**
 * The width of the mini panel when it stands beside the calendar.
 *
 * Seven 48 dp columns and the panel's padding: the panel is exactly as wide as
 * the grid it holds, so no column has to be narrower than a finger.
 */
internal val MINI_PANEL_WIDTH = MINI_MATRIX_MIN_WIDTH + MINI_PANEL_PADDING * 2f
