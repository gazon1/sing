@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.logic.YearMonth
import com.singularity.todo.feature.calendar.domain.logic.headerLabel
import com.singularity.todo.feature.calendar.domain.logic.monthGridDates
import com.singularity.todo.feature.calendar.domain.model.CalendarViewMode
import com.singularity.todo.feature.calendar.domain.state.CalendarIntent
import com.singularity.todo.feature.calendar.domain.state.CalendarUiState
import com.singularity.todo.feature.calendar.presentation.screen.CalendarContent
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The month pager's coordinates.
 *
 * A pager's page index means a month only relative to something. When that something was
 * the anchor, one swipe changed the meaning of the page the user had just reached: the
 * effect that read the settled page read it as the month the user chose and, after the
 * anchor moved, as the month after it. The calendar then committed that month too, and
 * the next one — the months walked away on their own while the header showed a month
 * nobody had asked for.
 *
 * These tests pin the behaviour the fix is about: one swipe is one month, the header
 * names the month on screen, and a month the calendar is sent to is the month it shows.
 */
@Tag("fast")
class MonthPagerBehaviourTest {
    private val anchor = LocalDate(2026, 10, 1)

    @Test
    fun `a swipe commits one month and the header names it`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(
                            state = loadedState(anchor),
                            onIntent = { intent ->
                                if (intent is CalendarIntent.MonthPageChanged) committed += intent.month
                            },
                        )
                    }
                }
            }

            assertTextDisplayed("October 2026")

            dragGridLeft()
            waitForIdle()

            assertEquals(
                listOf(YearMonth(2026, Month.NOVEMBER)),
                committed,
                "one swipe commits one month",
            )
            assertTextDisplayed("November 2026")
            assertTagDisplayed(TestTags.calendarDay("2026-11-20"))
        }

    @Test
    fun `a second swipe commits the month after the first one`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(
                            state = loadedState(anchor),
                            onIntent = { intent ->
                                if (intent is CalendarIntent.MonthPageChanged) committed += intent.month
                            },
                        )
                    }
                }
            }

            dragGridLeft()
            waitForIdle()
            dragGridLeft()
            waitForIdle()

            assertEquals(
                listOf(YearMonth(2026, Month.NOVEMBER), YearMonth(2026, Month.DECEMBER)),
                committed,
                "each swipe commits the month it reached",
            )
            assertTextDisplayed("December 2026")
        }

    @Test
    fun `a swipe back commits the month before`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(
                            state = loadedState(anchor),
                            onIntent = { intent ->
                                if (intent is CalendarIntent.MonthPageChanged) committed += intent.month
                            },
                        )
                    }
                }
            }

            dragGridRight()
            waitForIdle()

            assertEquals(
                listOf(YearMonth(2026, Month.SEPTEMBER)),
                committed,
                "a swipe back commits the month before",
            )
            assertTextDisplayed("September 2026")
        }

    @Test
    fun `a month at the end of the supported years is shown all the same`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()
            val anchorState = mutableStateOf(anchor)

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = { committed += it },
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            // The last month of the supported years: the pager has to scroll to the
            // page that holds it, or the grid keeps showing the month it had.
            anchorState.value = LocalDate(2200, 12, 1)
            waitForIdle()

            assertTagDisplayed(TestTags.calendarDay("2200-12-20"))
            assertEquals(
                emptyList(),
                committed,
                "the anchor came from outside — the calendar shows that month, " +
                    "it does not report a month nobody swiped to",
            )
        }

    @Test
    fun `a month inside the reach of the pager is shown all the same`() =
        runIsolatedComposeTest {
            val anchorState = mutableStateOf(anchor)

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = {},
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            anchorState.value = LocalDate(2027, 3, 1)
            waitForIdle()

            assertTagDisplayed(TestTags.calendarDay("2027-03-20"))
        }

    @Test
    fun `a jump to a month far away shows that month`() =
        runIsolatedComposeTest {
            val state = mutableStateOf(loadedState(anchor))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(
                            state = state.value,
                            onIntent = {},
                        )
                    }
                }
            }

            assertTextDisplayed("October 2026")

            // The calendar is sent to a month far from where it was: the pager
            // scrolls to the page that holds the month.
            state.value = loadedState(LocalDate(2200, 12, 1))
            waitForIdle()

            assertTextDisplayed("December 2200")
            assertTagDisplayed(TestTags.calendarDay("2200-12-20"))
        }

    @Test
    fun `a jump away from the edge of the domain shows that month`() =
        runIsolatedComposeTest {
            // The calendar opens at the last month of the supported years: the pager's
            // window is short there, and the jump below makes it longer again — the
            // page of the month has to be a page the pager knows.
            val state = mutableStateOf(loadedState(LocalDate(2200, 12, 1)))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        CalendarContent(
                            state = state.value,
                            onIntent = {},
                        )
                    }
                }
            }

            assertTextDisplayed("December 2200")

            state.value = loadedState(LocalDate(2000, 1, 1))
            waitForIdle()

            assertTextDisplayed("January 2000")
            assertTagDisplayed(TestTags.calendarDay("2000-01-20"))
        }

    @Test
    fun `a jump away from the edge of the domain commits no month`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()
            val anchorState = mutableStateOf(LocalDate(2200, 12, 1))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = { committed += it },
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            // The calendar is sent from the last month of the supported years to a
            // month far in the past. The pager has to change its coordinates to
            // reach it — and a coordinate change that lands on a month nobody
            // asked for is a month the calendar commits on its own.
            anchorState.value = LocalDate(2000, 1, 1)
            waitForIdle()

            assertEquals(
                emptyList(),
                committed,
                "the calendar was sent to a month — that is not a swipe, so it commits nothing",
            )
            assertTagDisplayed(TestTags.calendarDay("2000-01-20"))
        }

    @Test
    fun `the pager is not trapped at the edge of its reach`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()
            val anchorState = mutableStateOf(anchor)

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = { committed += it },
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            // A month near the far end of what the pager can reach.
            anchorState.value = LocalDate(2036, 10, 1)
            waitForIdle()
            assertTagDisplayed(TestTags.calendarDay("2036-10-20"))

            // One month further: the pager has to make room for the month after it.
            dragGridLeft()
            waitForIdle()

            assertEquals(
                listOf(YearMonth(2036, Month.NOVEMBER)),
                committed,
                "one swipe is one month, at the edge of the reach as everywhere else",
            )
            assertTagDisplayed(TestTags.calendarDay("2036-11-20"))
        }

    @Test
    fun `the pager stops at the end of the supported years`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()
            val anchorState = mutableStateOf(LocalDate(2200, 12, 1))

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = { committed += it },
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            assertTagDisplayed(TestTags.calendarDay("2200-12-20"))

            // The last month of the supported years: there is no month after it, so
            // the swipe has nothing to commit — and the pager has to stay on the page
            // it is on rather than drift off the end of its pages.
            dragGridLeft()
            waitForIdle()

            assertEquals(
                emptyList(),
                committed,
                "there is no month after the last one the calendar supports",
            )
            assertTagDisplayed(TestTags.calendarDay("2200-12-20"))
        }

    @Test
    fun `anchor changes that follow each other settle on the last one`() =
        runIsolatedComposeTest {
            val committed = mutableListOf<YearMonth>()
            val anchorState = mutableStateOf(anchor)

            setContent {
                ProvideCalendarPalette {
                    MaterialTheme {
                        MonthGridView(
                            monthAnchor = anchorState.value,
                            today = anchor,
                            selectedDate = anchor,
                            tasksByDate = persistentMapOf(),
                            onDayClick = {},
                            onTaskClick = {},
                            onMonthPageChanged = { committed += it },
                            onEmptyCellLongPress = {},
                            modifier = Modifier.size(420.dp, 600.dp),
                        )
                    }
                }
            }

            anchorState.value = LocalDate(2027, 3, 1)
            anchorState.value = LocalDate(2027, 4, 1)
            anchorState.value = LocalDate(2027, 5, 1)
            waitForIdle()

            assertTagDisplayed(TestTags.calendarDay("2027-05-20"))
            assertEquals(
                emptyList(),
                committed,
                "the calendar was sent to a month — that is not a swipe, so it commits nothing",
            )

            anchorState.value = LocalDate(2027, 6, 1)
            waitForIdle()

            assertTagDisplayed(TestTags.calendarDay("2027-06-20"))
            assertEquals(
                emptyList(),
                committed,
                "the second jump commits nothing either",
            )
        }

    /**
     * Drags the month grid a whole page to the left — the gesture that moves the calendar
     * one month forward.
     */
    private suspend fun androidx.compose.ui.test.DesktopComposeUiTest.dragGridLeft() {
        awaitTag(TestTags.CALENDAR_MONTH_GRID).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(-40f, 0f)) }
            up()
        }
    }

    /** The gesture that moves the calendar one month back. */
    private suspend fun androidx.compose.ui.test.DesktopComposeUiTest.dragGridRight() {
        awaitTag(TestTags.CALENDAR_MONTH_GRID).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(40f, 0f)) }
            up()
        }
    }

    private fun loadedState(anchor: LocalDate): CalendarUiState.Loaded =
        CalendarUiState.Loaded(
            anchor = anchor,
            viewMode = CalendarViewMode.MONTH,
            visibleDates = monthGridDates(anchor).toImmutableList(),
            tasksByDate = persistentMapOf(),
            now = LocalDateTime(2026, 10, 15, 12, 0),
            selectedDate = anchor,
            headerLabel = monthHeader(anchor),
        )

    /** The header the calendar shows for the month it is on. */
    private fun monthHeader(anchor: LocalDate): String = headerLabel(anchor, CalendarViewMode.MONTH)
}
