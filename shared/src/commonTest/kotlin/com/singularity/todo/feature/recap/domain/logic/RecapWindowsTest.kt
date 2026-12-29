package com.singularity.todo.feature.recap.domain.logic

import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * The windows of the periods, in the user's own zone.
 *
 * A period is a calendar period, not a span of twenty-four hours: the day the
 * user lives in is twenty-three hours long when the clocks change, and the week
 * that contains the change is not seven times twenty-four hours either. A window
 * built by adding twenty-four hours to a timestamp drifts by an hour twice a
 * year, and a recap of the wrong day is a fact that is wrong.
 */
@Tag("fast")
class RecapWindowsTest {
    private val berlin = TimeZone.of("Europe/Berlin")

    @Test
    fun `the day window is the calendar day in the user's zone`() {
        val window = RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 10), berlin)

        assertEquals(24.hours, window.end - window.start, "an ordinary day is twenty-four hours")
        assertEquals(
            LocalDate(2026, 3, 10),
            kotlinx.datetime.Instant
                .fromEpochMilliseconds(window.start.toEpochMilliseconds())
                .toLocalDateTime(berlin)
                .date,
            "the window starts on the day it was asked about, in the user's zone",
        )
    }

    @Test
    fun `the window ends where the next one begins`() {
        val today = RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 10), berlin)
        val tomorrow = RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 11), berlin)

        assertEquals(
            today.end,
            tomorrow.start,
            "the windows are half-open and tile the calendar without a gap or an overlap",
        )
    }

    @Test
    fun `the day of the clock change is twenty-three hours long`() {
        // The last Sunday of March 2026: in Berlin the clocks go from 02:00 to 03:00.
        val window = RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 29), berlin)

        assertEquals(
            23.hours,
            window.end - window.start,
            "a calendar day is not twenty-four hours when the clocks change",
        )
    }

    @Test
    fun `the week starts on Monday`() {
        // A Sunday: the week it falls into is the one that began five days earlier.
        val window = RecapWindows.windowOf(RecapPeriod.Week, LocalDate(2026, 3, 29), berlin)

        assertEquals(
            LocalDate(2026, 3, 23),
            kotlinx.datetime.Instant
                .fromEpochMilliseconds(window.start.toEpochMilliseconds())
                .toLocalDateTime(berlin)
                .date,
            "the week starts on Monday, the way the calendar the user reads starts it",
        )
    }

    @Test
    fun `the week of the clock change is not seven times twenty-four hours`() {
        val window = RecapWindows.windowOf(RecapPeriod.Week, LocalDate(2026, 3, 29), berlin)

        assertEquals(
            167.hours,
            window.end - window.start,
            "the week that contains the clock change is an hour short",
        )
    }

    @Test
    fun `the closed windows do not include the running period`() {
        val windows = RecapWindows.closedWindows(RecapPeriod.Day, LocalDate(2026, 3, 10), berlin, limit = 3)

        assertEquals(3, windows.size, "the bound is how many closed periods are recapped")
        assertTrue(
            windows.none { window ->
                window.start == RecapWindows.windowOf(RecapPeriod.Day, LocalDate(2026, 3, 10), berlin).start
            },
            "the period the user is living in has not closed, and a recap of it would be a record of a day that has not happened yet",
        )
    }

    @Test
    fun `the closed windows are the ones before today, newest first`() {
        val windows = RecapWindows.closedWindows(RecapPeriod.Day, LocalDate(2026, 3, 10), berlin, limit = 3)
        val dates =
            windows.map { window ->
                kotlinx.datetime.Instant
                    .fromEpochMilliseconds(window.start.toEpochMilliseconds())
                    .toLocalDateTime(berlin)
                    .date
            }

        assertEquals(
            listOf(LocalDate(2026, 3, 9), LocalDate(2026, 3, 8), LocalDate(2026, 3, 7)),
            dates,
            "the newest closed period comes first",
        )
    }

    @Test
    fun `the closed weeks step by a week`() {
        val windows = RecapWindows.closedWindows(RecapPeriod.Week, LocalDate(2026, 3, 10), berlin, limit = 2)
        val dates =
            windows.map { window ->
                kotlinx.datetime.Instant
                    .fromEpochMilliseconds(window.start.toEpochMilliseconds())
                    .toLocalDateTime(berlin)
                    .date
            }

        assertEquals(
            listOf(LocalDate(2026, 3, 2), LocalDate(2026, 2, 23)),
            dates,
            "a week ago is a week, not a day",
        )
    }
}
