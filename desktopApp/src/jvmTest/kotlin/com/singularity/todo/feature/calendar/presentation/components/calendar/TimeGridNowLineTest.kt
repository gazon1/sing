@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.calendar.presentation.components.calendar

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.captureToImage
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.calendar.domain.model.CalendarTaskUi
import com.singularity.todo.feature.calendar.presentation.theme.LocalCalendarPalette
import com.singularity.todo.feature.calendar.presentation.theme.ProvideCalendarPalette
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import com.singularity.todo.test.helpers.unclippedBoundsOfTag
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The now-line of the time grid.
 *
 * The line answers two questions at once — where is now, and is now on the
 * days I am looking at — so both are pinned here, from a time the test
 * chooses. The time used to be read from the system clock inside the grid,
 * which meant the only way to test the line was to hope the machine's clock
 * was in the right place.
 */
@Tag("slow")
@Tag("slow:compose")
class TimeGridNowLineTest {
    private val today = LocalDate(2026, 10, 12)

    /** The seven days of the week the grid shows. */
    private val week: ImmutableList<LocalDate> =
        persistentListOf(
            LocalDate(2026, 10, 12),
            LocalDate(2026, 10, 13),
            LocalDate(2026, 10, 14),
            LocalDate(2026, 10, 15),
            LocalDate(2026, 10, 16),
            LocalDate(2026, 10, 17),
            LocalDate(2026, 10, 18),
        )

    /** The now-indicator colour the palette handed the grid. */
    private var nowIndicatorArgb: Int = 0

    @Test
    fun `the now-line is drawn when today is among the displayed days`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30))

            assertTagDisplayed(TestTags.CALENDAR_NOW_LINE)
        }

    @Test
    fun `the now-line is absent when today is not among the displayed days`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 20, 14, 30))

            assertTagNotExists(TestTags.CALENDAR_NOW_LINE)
        }

    @Test
    fun `the now-line sits at the current minute of the current hour`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30))

            waitForIdle()
            val row = unclippedBoundsOfTag(TestTags.calendarHourRow(14))
            val line = unclippedBoundsOfTag(TestTags.CALENDAR_NOW_LINE)

            // A 64 dp hour, 30 minutes in: half way down the row.
            assertEquals(
                32f,
                (line.top - row.top).value,
                1.5f,
                "the line is not at the current minute of the current hour",
            )
        }

    @Test
    fun `the now-line is drawn in the palette's now-indicator colour`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30))

            waitForIdle()
            val pixels =
                awaitTag(TestTags.CALENDAR_NOW_LINE).captureToImage().toPixelMap()
            val painted =
                buildSet {
                    for (x in 0 until pixels.width) {
                        for (y in 0 until pixels.height) {
                            add(pixels[x, y].toArgb())
                        }
                    }
                }
            assertTrue(
                painted.contains(nowIndicatorArgb),
                "the now-line is not painted in the palette's now-indicator colour",
            )
        }

    @Test
    fun `the grid opens at the first hour in the small hours`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 0, 30))

            waitForIdle()
            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_HOUR_GRID)
            val firstRow = unclippedBoundsOfTag(TestTags.calendarHourRow(0))

            assertEquals(
                0f,
                (firstRow.top - grid.top).value,
                1.5f,
                "the grid did not open at midnight",
            )
        }

    @Test
    fun `the grid opens at the last hour in the late evening`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 23, 30))

            waitForIdle()
            val grid = unclippedBoundsOfTag(TestTags.CALENDAR_HOUR_GRID)
            val lastRow = unclippedBoundsOfTag(TestTags.calendarHourRow(23))

            // The column cannot scroll past its end, so the last hour is the
            // one at the bottom rather than the one at the top. What matters
            // is that it is on screen and that the grid did not ask for an
            // hour that does not exist.
            assertEquals(
                0f,
                (grid.bottom - lastRow.bottom).value,
                1.5f,
                "the grid did not open at the last hour of the day",
            )
            assertTagNotExists(TestTags.calendarHourRow(0))
        }

    private fun DesktopComposeUiTest.grid(
        now: LocalDateTime,
        dates: ImmutableList<LocalDate> = persistentListOf(today),
        tasksByDate: ImmutableMap<LocalDate, ImmutableList<CalendarTaskUi>> = persistentMapOf(),
    ) {
        setContent {
            ProvideCalendarPalette {
                MaterialTheme {
                    nowIndicatorArgb = LocalCalendarPalette.current.nowIndicator.toArgb()
                    TimeGridView(
                        dates = dates,
                        tasksByDate = tasksByDate,
                        now = now,
                    )
                }
            }
        }
    }

    /** The width of the first day column of an hour row. */
    private fun DesktopComposeUiTest.columnWidth(hour: Int): Float {
        val column = unclippedBoundsOfTag(TestTags.calendarHourColumn(hour, 0))
        return (column.right - column.left).value
    }

    // ─── the line's horizontal geometry ────────────────────────────────────
    //
    // The line is drawn over the day columns. It used to be a child of the
    // same Row the columns are, and a Row measures its unweighted children
    // first: a line that fills the width took everything that was left after
    // the hour gutter, and the columns of that hour were left with nothing.
    // These tests are about that: where the line is, and what the columns
    // around it look like.

    @Test
    fun `the now-line starts where the day columns start, after the hour gutter`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30), dates = week)

            waitForIdle()
            val firstColumn = unclippedBoundsOfTag(TestTags.calendarHourColumn(14, 0))
            val line = unclippedBoundsOfTag(TestTags.CALENDAR_NOW_LINE)

            assertEquals(
                firstColumn.left.value,
                line.left.value,
                1.5f,
                "the now-line does not start where the day columns start — " +
                    "it reaches over the hour gutter",
            )
        }

    @Test
    fun `the now-line reaches the right edge of the grid`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30), dates = week)

            waitForIdle()
            val row = unclippedBoundsOfTag(TestTags.calendarHourRow(14))
            val lastColumn = unclippedBoundsOfTag(TestTags.calendarHourColumn(14, 6))
            val line = unclippedBoundsOfTag(TestTags.CALENDAR_NOW_LINE)

            assertEquals(
                row.right.value,
                line.right.value,
                1.5f,
                "the now-line stops before the right edge of the grid",
            )
            assertTrue(
                line.right.value >= lastColumn.right.value - 1.5f,
                "the now-line stops before the last day column",
            )
        }

    @Test
    fun `the day columns keep their width in the hour the now-line is drawn in`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(now = LocalDateTime(2026, 10, 12, 14, 30), dates = week)

            waitForIdle()
            val inTheLineHour = columnWidth(14)
            val above = columnWidth(15)
            val below = columnWidth(16)

            assertEquals(
                above,
                inTheLineHour,
                1f,
                "the day columns of the hour the now-line is drawn in are " +
                    inTheLineHour + " wide, the ones of the next hour are " + above,
            )
            assertEquals(
                below,
                inTheLineHour,
                1f,
                "the day columns of the hour the now-line is drawn in are " +
                    inTheLineHour + " wide, the ones of the hour below are " + below,
            )
        }

    @Test
    fun `the tasks of the hour the now-line is drawn in are still there`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(
                now = LocalDateTime(2026, 10, 12, 14, 30),
                dates = week,
                tasksByDate =
                    persistentMapOf(
                        today to
                            persistentListOf(
                                CalendarTaskUi(
                                    id =
                                        com.singularity.todo.feature.tasks.domain.model.TaskId
                                            .fromString("t1"),
                                    title = "Standup",
                                    date = today,
                                    isAllDay = false,
                                    startTime = LocalTime(14, 0),
                                ),
                            ),
                    ),
            )

            waitForIdle()
            assertTextDisplayed("Standup")
        }

    @Test
    fun `the now-line belongs to the day the clock has rolled over to`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            // 23:30 in UTC is already the next day two hours east: the local
            // reading of that instant is the next day, and the line belongs to
            // it — not to the day the grid is showing.
            grid(
                now = LocalDateTime(2026, 10, 13, 1, 30),
                dates = persistentListOf(LocalDate(2026, 10, 12)),
            )

            assertTagNotExists(TestTags.CALENDAR_NOW_LINE)
        }

    @Test
    fun `the now-line is drawn on the day the clock has rolled over to`() =
        runIsolatedComposeTest(width = 360, height = 800) {
            grid(
                now = LocalDateTime(2026, 10, 13, 1, 30),
                dates = persistentListOf(LocalDate(2026, 10, 13)),
            )

            assertTagDisplayed(TestTags.CALENDAR_NOW_LINE)
        }
}
