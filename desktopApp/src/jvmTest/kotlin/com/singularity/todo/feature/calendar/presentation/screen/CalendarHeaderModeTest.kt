@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.screen

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.logic.headerLabel
import com.singularity.todo.feature.calendar.domain.logic.visibleRange
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The name of the period the calendar is on.
 *
 * The bar's label used to be read off the month pager in every view, but the pager
 * belongs to the month view: it is the month grid that holds it, so in the other
 * views the pager keeps the page the month view left it on — and the label named a
 * month the calendar had left behind. The day view then showed the first of that
 * old month instead of the day that was picked.
 *
 * These tests say what the label names: the period the calendar is on, in every
 * view, and the month on screen while the month view is being dragged.
 */
@Tag("fast")
class CalendarHeaderModeTest {
    private val october = LocalDate(2026, 10, 1)
    private val november = LocalDate(2026, 11, 20)

    @Test
    fun `the day view names the day that is picked`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(october, CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            assertTextDisplayed("October 2026")

            // The calendar leaves the month view for the day view on a day in
            // another month: the label has to name that day, not the month the
            // pager was left on.
            state.value = state(november, CalendarViewMode.DAY)
            waitForIdle()

            assertTextDisplayed("November 20, 2026")
        }

    @Test
    fun `the week view names the week that is shown`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(october, CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            state.value = state(LocalDate(2026, 11, 18), CalendarViewMode.WEEK)
            waitForIdle()

            // The week of Wednesday 18 November 2026 runs from Monday the 16th to
            // Sunday the 22nd.
            assertTextDisplayed("November 16 – 22, 2026")
        }

    @Test
    fun `the four-day view names the four days that are shown`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(october, CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            state.value = state(LocalDate(2026, 11, 18), CalendarViewMode.FOUR_DAYS)
            waitForIdle()

            assertTextDisplayed("November 18 – 21, 2026")
        }

    @Test
    fun `the label follows the anchor in every view`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(october, CalendarViewMode.DAY))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            assertTextDisplayed("October 1, 2026")

            state.value = state(LocalDate(2026, 10, 2), CalendarViewMode.DAY)
            waitForIdle()
            assertTextDisplayed("October 2, 2026")

            state.value = state(LocalDate(2026, 10, 3), CalendarViewMode.WEEK)
            waitForIdle()
            assertTextDisplayed("September 28 – October 4, 2026")

            state.value = state(LocalDate(2026, 10, 3), CalendarViewMode.FOUR_DAYS)
            waitForIdle()
            assertTextDisplayed("October 3 – 6, 2026")

            state.value = state(LocalDate(2026, 10, 3), CalendarViewMode.MONTH)
            waitForIdle()
            assertTextDisplayed("October 2026")
        }

    @Test
    fun `coming back to the month view shows the month of the anchor`() =
        runIsolatedComposeTest {
            val intents = mutableListOf<CalendarIntent>()
            val state = mutableStateOf(state(october, CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = { intents += it })
                    }
                }
            }

            // The calendar goes to the day view and the day it is on is in another
            // month; the pager keeps the page the month view left it on.
            state.value = state(november, CalendarViewMode.DAY)
            waitForIdle()
            assertTextDisplayed("November 20, 2026")

            // And back to the month view: the grid shows the month of the anchor.
            state.value = state(november, CalendarViewMode.MONTH)
            waitForIdle()

            assertTextDisplayed("November 2026")
            assertTagDisplayed(TestTags.calendarDay("2026-11-20"))
            assertEquals(
                emptyList(),
                intents.filterIsInstance<CalendarIntent.MonthPageChanged>(),
                "the calendar was sent to a month — that is not a swipe, so it commits nothing",
            )
        }

    @Test
    fun `the month view names the month on screen while it is dragged`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(october, CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            assertTextDisplayed("October 2026")

            awaitTag(TestTags.CALENDAR_MONTH_GRID).performTouchInput {
                down(center)
                repeat(10) { moveBy(Offset(-40f, 0f)) }
                up()
            }
            waitForIdle()

            assertTextDisplayed("November 2026")
        }

    @Test
    fun `an anchor outside the supported years shows the nearest supported month`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(state(LocalDate(2201, 1, 15), CalendarViewMode.MONTH))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(state = state.value, onIntent = {})
                    }
                }
            }

            // January 2201 is not a month the calendar supports: the nearest month
            // it does support is December 2200, and that is the month it shows.
            assertTextDisplayed("December 2200")
            assertTagDisplayed(TestTags.calendarDay("2200-12-20"))
        }

    /** The state the calendar's ViewModel would hand the screen. */
    private fun state(
        anchor: LocalDate,
        viewMode: CalendarViewMode,
    ): CalendarUiState.Loaded =
        CalendarUiState.Loaded(
            anchor = anchor,
            viewMode = viewMode,
            visibleDates = visibleRange(anchor, viewMode).toImmutableList(),
            tasksByDate = persistentMapOf(),
            now = LocalDateTime(2026, 10, 15, 12, 0),
            selectedDate = anchor,
            headerLabel = headerLabel(anchor, viewMode),
        )
}
