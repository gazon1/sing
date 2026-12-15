package com.singularity.todo.feature.calendar

import com.singularity.todo.feature.calendar.domain.logic.MonthWindow
import com.singularity.todo.feature.calendar.domain.logic.SUPPORTED_FIRST_MONTH
import com.singularity.todo.feature.calendar.domain.logic.SUPPORTED_LAST_MONTH
import com.singularity.todo.feature.calendar.domain.logic.YearMonth
import kotlinx.datetime.Month
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pager's window: which month each of its pages holds.
 *
 * The window is the pager's coordinate system, and the property the calendar depends on
 * is that a page index means one month for as long as the window stands: the index is
 * read the same way before and after the calendar commits a month.
 */
@Tag("fast")
class MonthWindowTest {
    private val base = YearMonth(2026, Month.SEPTEMBER)

    @Test
    fun `a page holds one month and the month holds one page`() {
        val window = MonthWindow(base)
        val page = window.pageForMonth(base)!!

        assertEquals(base, window.monthForPage(page))
    }

    @Test
    fun `the pages of the window are the months of its range, in order`() {
        val window = MonthWindow(base)
        val months = (0 until window.pageCount).map { window.monthForPage(it)!! }

        assertEquals(window.firstMonth, months.first())
        assertEquals(window.lastMonth, months.last())
        months.zipWithNext { first, second ->
            assertEquals(1, second.monthIndex - first.monthIndex, "the months follow each other")
        }
    }

    @Test
    fun `a month outside the window has no page`() {
        val window = MonthWindow(base)

        assertNull(window.pageForMonth(YearMonth(1900, Month.JANUARY)))
        assertFalse(window.contains(YearMonth(1900, Month.JANUARY)))
        assertTrue(window.contains(base))
    }

    @Test
    fun `a page outside the window has no month`() {
        val window = MonthWindow(base)

        assertNull(window.monthForPage(-1))
        assertNull(window.monthForPage(window.pageCount))
    }

    @Test
    fun `the window is short on the past side at the first month of the domain`() {
        val window = MonthWindow(SUPPORTED_FIRST_MONTH)

        assertEquals(SUPPORTED_FIRST_MONTH, window.firstMonth)
        assertEquals(0, window.pageForMonth(SUPPORTED_FIRST_MONTH))
        assertTrue(window.isAtEdge(SUPPORTED_FIRST_MONTH))
        assertTrue(window.pageCount > 0)
    }

    @Test
    fun `the window is short on the future side at the last month of the domain`() {
        val window = MonthWindow(SUPPORTED_LAST_MONTH)

        assertEquals(SUPPORTED_LAST_MONTH, window.lastMonth)
        assertEquals(window.pageCount - 1, window.pageForMonth(SUPPORTED_LAST_MONTH))
        assertTrue(window.isAtEdge(SUPPORTED_LAST_MONTH))
        assertTrue(window.pageCount > 0)
    }

    @Test
    fun `the middle month of the window is not an edge`() {
        val window = MonthWindow(base)

        assertFalse(window.isAtEdge(base))
        assertTrue(window.isAtEdge(window.firstMonth))
        assertTrue(window.isAtEdge(window.lastMonth))
    }

    @Test
    fun `centring the window on a month moves the base and keeps the reach`() {
        val window = MonthWindow(base)
        val moved = window.centredOn(YearMonth(2027, Month.MARCH))

        assertEquals(YearMonth(2027, Month.MARCH), moved.base)
        assertEquals(window.span, moved.span)
        assertEquals(
            YearMonth(2027, Month.MARCH),
            moved.monthForPage(moved.pageForMonth(YearMonth(2027, Month.MARCH))!!),
        )
    }

    @Test
    fun `centring the window on a month outside the reach still lands inside the domain`() {
        val window = MonthWindow(base)
        val moved = window.centredOn(SUPPORTED_LAST_MONTH)

        assertEquals(SUPPORTED_LAST_MONTH, moved.lastMonth)
        assertTrue(moved.firstMonth.monthIndex >= SUPPORTED_FIRST_MONTH.monthIndex)
    }

    @Test
    fun `a negative reach is rejected`() {
        assertFailsWith<IllegalArgumentException> { MonthWindow(base, span = -1) }
    }
}
