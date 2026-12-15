@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.screen

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.assertTagDisplayed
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
 * The mini calendar on a window with room for both.
 *
 * Below 768 dp the panel is a layer over the grid: a scrim, and a tap outside
 * closes it. Above it the panel stands beside the calendar, and that is a
 * different arrangement — there is nothing over the calendar to dismiss, and
 * a layer that dimmed a calendar which is fully visible would be a lie about
 * what is on the screen.
 *
 * These tests pin the wide arrangement, because the narrow one was the one
 * that was broken and the wide one is the one nobody looks at.
 */
@Tag("slow")
@Tag("slow:compose")
class CalendarContentWidePanelTest {
    private val anchor = LocalDate(2026, 10, 1)
    private val today = LocalDate(2026, 10, 12)
    private val window = 1024

    private fun state(selectionMode: Boolean = false) =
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
            isDateSelectionMode = selectionMode,
        )

    @Test
    fun `the panel stands beside the calendar and covers none of it`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_MONTH_GRID)
            val controls = unclippedBoundsOfTag(TestTags.CALENDAR_CONTROLS)

            assertTrue(
                panel.left >= grid.right - 1.dp,
                "the panel is not beside the grid: the grid ends at " + grid.right +
                    " and the panel starts at " + panel.left,
            )
            assertTrue(
                panel.right <= window.dp,
                "the panel runs past the window: " + panel,
            )
            assertTrue(
                controls.right <= panel.left + 1.dp,
                "the panel covers the calendar's controls: they end at " +
                    controls.right + " and the panel starts at " + panel.left,
            )
        }

    @Test
    fun `nothing is layered over the calendar when the panel is beside it`() =
        runIsolatedComposeTest(width = window, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            // A scrim over a calendar that is fully visible would dim the
            // whole screen and promise a dismissal that has no outside to
            // tap: the layer belongs to the overlay mode only.
            assertTagNotExists(TestTags.CALENDAR_MINI_SCRIM)
        }

    @Test
    fun `a date is still picked and the panel still closes beside the calendar`() =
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
    fun `the close control still closes the panel beside the calendar`() =
        runIsolatedComposeTest(width = window, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            awaitTag(TestTags.CALENDAR_MINI_CLOSE).performClick()

            assertEquals(
                listOf(CalendarIntent.DismissMiniCalendar),
                intents.toList(),
                "the close control must close the panel exactly once",
            )
        }

    @Test
    fun `the selection bar sits under the grid at a desktop width`() =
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

    // ─── the boundary between the two arrangements ─────────────────────────
    //
    // 768 dp is where the panel stops being a layer over the calendar and
    // starts being a column beside it. The boundary itself was never
    // measured: the tests spoke of 360 dp and 1024 dp, and the width in
    // between — the one that decides which of the two arrangements a window
    // gets — was untested on both sides of the line.

    /** One dp below the width from which the panel stands beside the calendar. */
    private val justNarrow = 767

    /** The width from which the panel stands beside the calendar. */
    private val justWide = 768

    @Test
    fun `at 767 dp the panel is a layer over the calendar`() =
        runIsolatedComposeTest(width = justNarrow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.CALENDAR_MINI_SCRIM)

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_MONTH_GRID)
            assertTrue(
                panel.left < grid.right,
                "the panel stands beside the calendar at 767 dp — it starts at " +
                    panel.left + " and the grid ends at " + grid.right,
            )
            assertTrue(
                panel.right <= justNarrow.dp,
                "the panel runs past the window: " + panel,
            )
        }

    @Test
    fun `at 767 dp a tap outside the panel dismisses it`() =
        runIsolatedComposeTest(width = justNarrow, height = 800) {
            val intents = mutableListOf<CalendarIntent>()
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = { intents += it })
                }
            }

            awaitTag(TestTags.CALENDAR_MINI_SCRIM).performTouchInput {
                click(Offset(300f, 8f))
            }

            assertEquals(
                listOf(CalendarIntent.DismissMiniCalendar),
                intents.toList(),
                "a tap outside the panel must dismiss it, and nothing else",
            )
        }

    @Test
    fun `at 768 dp the panel stands beside the calendar and nothing is layered over it`() =
        runIsolatedComposeTest(width = justWide, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            assertTagNotExists(TestTags.CALENDAR_MINI_SCRIM)

            val panel = unclippedBoundsOfTag(TestTags.CALENDAR_MINI_PANEL)
            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_MONTH_GRID)
            assertTrue(
                panel.left >= grid.right - 1.dp,
                "the panel is a layer over the calendar at 768 dp — the grid " +
                    "ends at " + grid.right + " and the panel starts at " + panel.left,
            )
            assertTrue(
                panel.right <= justWide.dp,
                "the panel runs past the window: " + panel,
            )
        }

    @Test
    fun `at 767 dp the calendar's controls are reachable`() =
        runIsolatedComposeTest(width = justNarrow, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.CALENDAR_CONTROLS)
            assertTagDisplayed(TestTags.CALENDAR_TODAY)
        }

    @Test
    fun `at 768 dp the calendar's controls are reachable`() =
        runIsolatedComposeTest(width = justWide, height = 800) {
            setContent {
                ProvideCalendarPalette {
                    CalendarContent(state = state(), onIntent = {})
                }
            }

            assertTagDisplayed(TestTags.CALENDAR_CONTROLS)
            assertTagDisplayed(TestTags.CALENDAR_TODAY)
        }

    @Test
    fun `at 767 dp the selection bar sits under the grid`() =
        runIsolatedComposeTest(width = justNarrow, height = 800) {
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
    fun `at 768 dp the selection bar sits under the grid`() =
        runIsolatedComposeTest(width = justWide, height = 800) {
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
