@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.screen

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagInMergedTree
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickTagFirst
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
 * The calendar screen with the mini calendar open on a phone-sized window.
 *
 * The panel used to be a fixed 340 dp column beside the calendar, which on a
 * 360 dp window left the calendar a 20 dp sliver. The panel is now a layer
 * over the calendar when there is no room for both, and these tests say what
 * that layer must not do: cover the bar, leave the window, or make a date
 * unreachable.
 */
@Tag("slow")
@Tag("slow:compose")
class CalendarContentNarrowTest {
    private val anchor = LocalDate(2026, 10, 1)
    private val today = LocalDate(2026, 10, 12)
    private val window = 360

    private fun state(
        miniOpen: Boolean = true,
        selectionMode: Boolean = false,
    ) = CalendarUiState.Loaded(
        anchor = anchor,
        viewMode = CalendarViewMode.MONTH,
        visibleDates = persistentListOf(today),
        tasksByDate = persistentMapOf(),
        now = LocalDateTime(2026, 10, 12, 10, 0),
        selectedDate = today,
        isMiniCalendarOpen = miniOpen,
        headerLabel = "October 2026",
        selectedDates = persistentSetOf(today),
        isDateSelectionMode = selectionMode,
    )

    /**
     * The overlay's scrim is the control that dismisses the mini calendar, and
     * the Maestro flow taps it. On a narrow window the mini calendar is a layer
     * over the grid, and the layer's scrim is the control that takes it away —
     * so it has to be addressable in the **merged** tree, the tree a flow drives.
     */
    @Test
    fun `the overlay's scrim is addressable in the merged tree`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            assertTagInMergedTree(TestTags.CALENDAR_MINI_SCRIM, "calendar mini overlay")
        }

    /**
     * The selection bar's two buttons are the only way out of the picking mode,
     * and the bar is a `Surface` — which merges its descendants. A button's tag
     * below a merging `Surface` is in the tree but not in the **merged** one, so
     * the buttons are proven addressable here rather than assumed.
     */
    @Test
    fun `the selection bar's buttons are addressable in the merged tree`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(selectionMode = true), onIntent = {})
                }
            }

            assertTagInMergedTree(TestTags.Calendar.SELECTION_BAR, "calendar selection bar")
            assertTagInMergedTree(TestTags.Calendar.CANCEL_SELECTION, "calendar selection bar")
            assertTagInMergedTree(TestTags.Calendar.CREATE_ON_SELECTED, "calendar selection bar")
        }

    @Test
    fun `the mini calendar stays inside the window and leaves the bar usable`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val close = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            assertTrue(
                close.left >= 0.dp && close.right <= window.dp,
                "the panel's close control runs past the window: " + close,
            )

            // Every date of the panel is reachable and inside the window: the
            // first and the last of the grid are the ones a fixed width used
            // to push out of sight.
            listOf("2026-10-01", "2026-10-15", "2026-10-31").forEach { date ->
                val cell = unclippedBoundsOfTag(TestTags.calendarMiniDay(date))
                assertTrue(
                    cell.left >= 0.dp && cell.right <= window.dp,
                    "the date " + date + " runs past the window: " + cell,
                )
                assertTrue(
                    cell.bottom - cell.top >= 48.dp,
                    "the date " + date + " is a " + (cell.bottom - cell.top) +
                        " tall target — the minimum is 48 dp",
                )
            }

            // The bar is what opens and closes the panel, so it has to stay
            // on screen while the panel is up.
            assertTagDisplayed(TestTags.CALENDAR_TODAY)
            assertTagDisplayed(TestTags.CALENDAR_CONTROLS)
            val controls = unclippedBoundsOfTag(TestTags.CALENDAR_CONTROLS)
            assertTrue(
                close.top >= controls.bottom,
                "the panel covers the bar: the panel starts at " + close.top +
                    ", the bar ends at " + controls.bottom,
            )
        }

    @Test
    fun `a tap outside the panel dismisses it`() =
        runIsolatedComposeTest(width = window, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            // Just under the top of the layer: the panel is anchored at the
            // bottom, so the top of the layer is the part that is not the panel.
            awaitTag(TestTags.CALENDAR_MINI_SCRIM).performTouchInput {
                click(Offset(180f, 8f))
            }

            assertEquals(
                listOf(CalendarIntent.DismissMiniCalendar),
                intents.toList(),
                "a tap outside the panel must dismiss it, and nothing else",
            )
        }

    @Test
    fun `picking a date dismisses the panel and keeps the date`() =
        runIsolatedComposeTest(width = window, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            clickTagFirst(TestTags.calendarMiniDay("2026-10-15"))

            assertEquals(
                listOf(
                    CalendarIntent.DayClicked(LocalDate(2026, 10, 15)),
                    CalendarIntent.DismissMiniCalendar,
                ),
                intents.toList(),
                "picking a date opens it and closes the panel — once each",
            )
        }

    @Test
    fun `the selection bar sits under the grid`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(selectionMode = true), onIntent = {})
                }
            }

            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_MONTH_GRID)
            val bar = unclippedBoundsOfTag(TestTags.Calendar.SELECTION_BAR)
            assertTrue(
                bar.top >= grid.bottom - 0.5.dp,
                "the selection bar is beside the grid, not under it: bar at " + bar.top +
                    ", grid ends at " + grid.bottom,
            )
        }

    @Test
    fun `the panel is gone when it is closed`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(miniOpen = false), onIntent = {})
                }
            }

            assertTagNotExists(TestTags.CALENDAR_MINI_CLOSE)
        }

    // ─── a window narrower than the seven columns of the grid ──────────────

    /** A window narrower than seven 48 dp columns. */
    private val narrowWindow = 320

    @Test
    fun `at 320 dp the panel stays inside the window and leaves the bar usable`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val close = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_CLOSE)
            assertTrue(
                close.left >= 0.dp && close.right <= narrowWindow.dp,
                "the panel's close control runs past the window: " + close,
            )

            assertTagDisplayed(TestTags.CALENDAR_TODAY)
            assertTagDisplayed(TestTags.CALENDAR_CONTROLS)
            val controls = unclippedBoundsOfTag(TestTags.CALENDAR_CONTROLS)
            assertTrue(
                close.top >= controls.bottom,
                "the panel covers the bar: the panel starts at " + close.top +
                    ", the bar ends at " + controls.bottom,
            )
        }

    @Test
    fun `at 320 dp the selection bar sits under the grid`() =
        runIsolatedComposeTest(width = narrowWindow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(selectionMode = true), onIntent = {})
                }
            }

            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_MONTH_GRID)
            val bar = unclippedBoundsOfTag(TestTags.Calendar.SELECTION_BAR)
            assertTrue(
                bar.top >= grid.bottom - 0.5.dp,
                "the selection bar is beside the grid, not under it: bar at " + bar.top +
                    ", grid ends at " + grid.bottom,
            )
        }
}
