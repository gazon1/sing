@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.screen

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.TouchTarget
import com.singularity.todo.feature.calendar.domain.logic.isoLocalDate
import com.singularity.todo.feature.calendar.domain.logic.monthGridDates
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.unclippedBoundsOfTag
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The mini calendar's date cells as things a finger can hit.
 *
 * The panel used to draw its dates at whatever size the grid gave them and its
 * close control at 20 dp, and the panel itself at a fixed 340 dp — so on a
 * 360 dp window the dates were small, the control was smaller, and the panel
 * pushed past the edge. These tests say what the cells and the control are
 * now, and they say it in two separate claims, because they are two separate
 * facts:
 *
 * - **The reservation.** The layout box of a cell is at least 48 dp in both
 *   directions. This is the claim that belongs to the layout: Compose expands
 *   the touch bounds of a small clickable to the platform minimum, so a
 *   pointer test alone would pass even for a control that is laid out at
 *   20 dp.
 * - **The reachability.** A pointer at the very edge of the reserved box
 *   reaches the cell. This is the claim that belongs to the control: it says
 *   the whole reserved area is the target and not just the painted circle in
 *   the middle of it.
 *
 * A cell that is 48 dp tall but overlaps its neighbour is worse than a small
 * one, so the cells are also measured against each other and against the
 * panel they live in.
 */
@Tag("slow")
@Tag("slow:compose")
class MiniCalendarTouchTargetTest {
    private val anchor = LocalDate(2026, 10, 1)
    private val today = LocalDate(2026, 10, 12)
    private val window = 360
    private val gridDates = monthGridDates(anchor)

    private fun state() =
        CalendarUiState.Loaded(
            anchor = anchor,
            viewMode = CalendarViewMode.MONTH,
            visibleDates = persistentListOf(today),
            tasksByDate = persistentMapOf(),
            now = LocalDateTime(2026, 10, 12, 10, 0),
            selectedDate = today,
            isMiniCalendarOpen = true,
            headerLabel = "October 2026",
            selectedDates = persistentSetOf(today),
        )

    private fun DesktopComposeUiTest.boundsOf(date: LocalDate): DpRect =
        unclippedBoundsOfTag(TestTags.calendarMiniDay(isoLocalDate(date)))

    @Test
    fun `every date of the mini calendar reserves the app's touch target`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            gridDates.forEach { date ->
                val cell = boundsOf(date)
                val width = cell.right - cell.left
                val height = cell.bottom - cell.top
                assertTrue(
                    width >= TouchTarget.MinSize,
                    "the date " + date + " is a " + width +
                        " wide target — the minimum is 48 dp",
                )
                assertTrue(
                    height >= TouchTarget.MinSize,
                    "the date " + date + " is a " + height +
                        " tall target — the minimum is 48 dp",
                )
            }
        }

    @Test
    fun `the dates of a week do not overlap each other and stay inside the panel`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)

            gridDates.chunked(7).forEach { week ->
                val cells = week.map { boundsOf(it) }
                cells.zipWithNext().forEach { (left, right) ->
                    assertTrue(
                        right.left >= left.right,
                        "two dates of the same week overlap: one ends at " +
                            left.right + " and the next starts at " + right.left,
                    )
                }
            }

            gridDates.forEach { date ->
                val cell = boundsOf(date)
                assertTrue(
                    cell.left >= panel.left && cell.right <= panel.right,
                    "the date " + date + " runs past the panel: " + cell +
                        " in a panel of " + panel,
                )
            }
        }

    @Test
    fun `a tap at the edge of a date's target still picks that date`() =
        runIsolatedComposeTest(width = window, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            // The first and the last cell of the grid: the two a panel that
            // is too wide pushes out of the window.
            listOf(gridDates.first(), gridDates.last()).forEach { date ->
                intents.clear()
                val tag = TestTags.calendarMiniDay(isoLocalDate(date))
                // The corner of the reserved box, not the centre of the
                // painted circle: the reservation is what the user aims at.
                awaitTag(tag).performTouchInput {
                    click(Offset(2f, 2f))
                }

                assertEquals(
                    listOf(CalendarIntent.DayClicked(date)),
                    intents.filterIsInstance<CalendarIntent.DayClicked>(),
                    "a tap at the edge of the target of " + date +
                        " did not reach the date",
                )
            }
        }

    @Test
    fun `the close control keeps its target and answers a tap at its edge`() =
        runIsolatedComposeTest(width = window, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            val close = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            val closeWidth = close.right - close.left
            val closeHeight = close.bottom - close.top
            assertTrue(
                closeWidth >= TouchTarget.MinSize && closeHeight >= TouchTarget.MinSize,
                "the close control is a " + closeWidth + " by " + closeHeight +
                    " target — the minimum is 48 dp",
            )

            awaitTag(TestTags.CALENDAR_MINI_CLOSE).performTouchInput {
                click(Offset(2f, 2f))
            }

            assertEquals(
                listOf(CalendarIntent.DismissMiniCalendar),
                intents.toList(),
                "a tap at the edge of the close control must close the panel",
            )
        }

    // ─── a window too narrow for seven 48 dp columns ──────────────────────
    //
    // Seven 48 dp columns need 336 dp of grid. A 320 dp window has 296 dp of
    // panel inside its padding, and the columns cannot all be that wide: at
    // 320 dp each of them came to 42 dp. The answer is not smaller dates —
    // the matrix scrolls sideways, and every date keeps its full 48 dp target
    // and stays reachable.

    /** A window narrower than the seven columns of a 48 dp grid. */
    private val narrowWindow = 320

    @Test
    fun `at 320 dp every date keeps a full-size target`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            gridDates.forEach { date ->
                val cell = boundsOf(date)
                val width = cell.right - cell.left
                val height = cell.bottom - cell.top
                assertTrue(
                    width >= TouchTarget.MinSize,
                    "the date " + date + " is a " + width +
                        " wide target — the minimum is 48 dp",
                )
                assertTrue(
                    height >= TouchTarget.MinSize,
                    "the date " + date + " is a " + height +
                        " tall target — the minimum is 48 dp",
                )
            }
        }

    @Test
    fun `at 320 dp the dates of a week do not overlap each other`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            gridDates.chunked(7).forEach { week ->
                val cells = week.map { boundsOf(it) }
                cells.zipWithNext().forEach { (left, right) ->
                    assertTrue(
                        right.left >= left.right,
                        "two dates of the same week overlap: one ends at " +
                            left.right + " and the next starts at " + right.left,
                    )
                }
            }
        }

    @Test
    fun `at 320 dp the panel and its scrolling area stay inside the window`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            val scroll = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_SCROLL)

            assertTrue(
                panel.left >= 0.dp && panel.right <= narrowWindow.dp,
                "the panel runs past the window: " + panel,
            )
            assertTrue(
                scroll.left >= panel.left && scroll.right <= panel.right,
                "the scrolling area of the panel runs past the panel: " +
                    scroll + " in a panel of " + panel,
            )
        }

    @Test
    fun `at 320 dp the last date of the grid is reachable by scrolling`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            val last = gridDates.last()
            awaitTag(TestTags.CALENDAR_MINI_SCROLL).performTouchInput {
                swipeLeft()
            }
            waitForIdle()

            val cell = boundsOf(last)
            assertTrue(
                cell.left >= 0.dp && cell.right <= narrowWindow.dp,
                "the last date of the grid is out of the window after the " +
                    "matrix was scrolled: " + cell,
            )

            intents.clear()
            awaitTag(TestTags.calendarMiniDay(isoLocalDate(last))).performTouchInput {
                click(Offset(2f, 2f))
            }
            assertEquals(
                listOf(CalendarIntent.DayClicked(last)),
                intents.filterIsInstance<CalendarIntent.DayClicked>(),
                "the last date of the grid cannot be picked after the matrix " +
                    "was scrolled",
            )
        }

    @Test
    fun `the weekday labels stand over the dates they name`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val firstWeek = gridDates.take(7)
            listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su").forEachIndexed { index, label ->
                val header = unclippedBoundsOfTag(TestTags.calendarMiniWeekday(label))
                val cell = boundsOf(firstWeek[index])
                val headerCenter = (header.left + header.right) / 2f
                val cellCenter = (cell.left + cell.right) / 2f
                assertTrue(
                    kotlin.math.abs((headerCenter - cellCenter).value) <= 2f,
                    "the label " + label + " does not stand over its column: the " +
                        "label is at " + headerCenter + " and the date at " + cellCenter,
                )
            }
        }

    @Test
    fun `the close control keeps its target at 320 dp`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val close = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            val closeWidth = close.right - close.left
            val closeHeight = close.bottom - close.top
            assertTrue(
                closeWidth >= TouchTarget.MinSize && closeHeight >= TouchTarget.MinSize,
                "the close control is a " + closeWidth + " by " + closeHeight +
                    " target — the minimum is 48 dp",
            )
        }

    // ─── a sheet with room to spare ────────────────────────────────────────
    //
    // The columns are 48 dp wide because that is the size of a target, not
    // because that is the size of the grid. A sheet that has more room than
    // the seven columns need gives the extra width to the columns, and the
    // grid fills the sheet instead of hugging its left edge and leaving the
    // rest of the panel empty.

    /** A window with room to spare: wider than the seven columns need. */
    private val wideWindow = 600

    @Test
    fun `a sheet with room to spare stretches the grid over its whole width`() =
        runIsolatedComposeTest(width = wideWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val scroll = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_SCROLL)
            val lastColumn = boundsOf(gridDates[6])
            assertTrue(
                lastColumn.right >= scroll.right - 1.dp,
                "the grid does not fill the matrix: the last column of the " +
                    "first week ends at " + lastColumn.right +
                    " and the matrix ends at " + scroll.right,
            )

            gridDates.forEach { date ->
                val cell = boundsOf(date)
                assertTrue(
                    cell.right - cell.left >= TouchTarget.MinSize,
                    "the date " + date + " is a " + (cell.right - cell.left) +
                        " wide target — the minimum is 48 dp",
                )
            }
        }

    // ─── a window too short for six weeks ─────────────────────────────────
    //
    // Six weeks of dates, the weekday labels and the header want about
    // 450 dp. A window with less height than that — a phone in landscape, a
    // split screen — cannot show all of it at once, and the panel used to
    // answer that by drawing the last weeks past its own bottom edge, where
    // no finger could reach them. The dates are the part that gives way: the
    // panel takes the height it is given, and the weeks scroll inside it.

    /** A window with less height than the six weeks of a month need. */
    private val shortWindow = 420

    @Test
    fun `a short window keeps the panel and the close control inside the window`() =
        runIsolatedComposeTest(width = window, height = shortWindow) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            assertTrue(
                panel.top >= 0.dp,
                "the panel runs past the top of the window: " + panel,
            )
            assertTrue(
                panel.bottom <= shortWindow.dp,
                "the panel runs past the bottom of the window: " + panel,
            )

            val close = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            assertTrue(
                close.top >= 0.dp && close.bottom <= shortWindow.dp,
                "the close control is out of the window: " + close,
            )
        }

    @Test
    fun `a short window scrolls the weeks and keeps the last one reachable`() =
        runIsolatedComposeTest(width = window, height = shortWindow) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            val last = gridDates.last()
            val before = boundsOf(last)
            assertTrue(
                before.bottom > panel.bottom ||
                    before.bottom - before.top < TouchTarget.MinSize,
                "the last week is already fully visible, so the window is not " +
                    "short enough for this test to mean anything: the date is at " +
                    before + " and the panel ends at " + panel.bottom,
            )

            // The header stays where it is: the weeks move, the month and the
            // close control do not.
            val closeBefore = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)

            awaitTag(TestTags.CALENDAR_MINI_SCROLL).performTouchInput {
                swipeUp()
            }
            waitForIdle()

            val after = boundsOf(last)
            assertTrue(
                after.top < before.top,
                "the weeks did not move when the matrix was scrolled up: the " +
                    "date was at " + before + " and is at " + after,
            )
            assertTrue(
                after.bottom - after.top >= TouchTarget.MinSize,
                "the last date is cut by the edge of the panel: the date is at " + after,
            )
            assertTrue(
                after.top >= panel.top && after.bottom <= panel.bottom,
                "the last week is still out of the panel after the matrix was " +
                    "scrolled up: the date is at " + after + " and the panel is " + panel,
            )

            val closeAfter = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            assertEquals(
                closeBefore,
                closeAfter,
                "the close control moved when the weeks were scrolled",
            )

            intents.clear()
            awaitTag(TestTags.calendarMiniDay(isoLocalDate(last))).performTouchInput {
                click(Offset(2f, 2f))
            }
            assertEquals(
                listOf(CalendarIntent.DayClicked(last)),
                intents.filterIsInstance<CalendarIntent.DayClicked>(),
                "the last date of the grid cannot be picked after the matrix " +
                    "was scrolled up",
            )
        }
}
