package com.singularity.todo.feature.calendar

import com.singularity.todo.feature.calendar.domain.logic.DEFAULT_MONTH_SPAN
import com.singularity.todo.feature.calendar.domain.logic.MonthWindow
import com.singularity.todo.feature.calendar.domain.logic.SUPPORTED_FIRST_MONTH
import com.singularity.todo.feature.calendar.domain.logic.SUPPORTED_LAST_MONTH
import com.singularity.todo.feature.calendar.domain.logic.SUPPORTED_MONTH_COUNT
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
 * read the same way before and after the calendar commits a month. The window the
 * calendar's pager uses holds every month the calendar supports, and it holds still.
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
        assertTrue(window.pageCount > 0)
    }

    @Test
    fun `the window is short on the future side at the last month of the domain`() {
        val window = MonthWindow(SUPPORTED_LAST_MONTH)

        assertEquals(SUPPORTED_LAST_MONTH, window.lastMonth)
        assertEquals(window.pageCount - 1, window.pageForMonth(SUPPORTED_LAST_MONTH))
        assertTrue(window.pageCount > 0)
    }

    @Test
    fun `the default reach is the ten years on each side of the base`() {
        val window = MonthWindow(base)

        assertEquals(DEFAULT_MONTH_SPAN, window.span)
        assertEquals(YearMonth(2016, Month.SEPTEMBER), window.firstMonth)
        assertEquals(YearMonth(2036, Month.SEPTEMBER), window.lastMonth)
    }

    @Test
    fun `a negative reach is rejected`() {
        assertFailsWith<IllegalArgumentException> { MonthWindow(base, span = -1) }
    }

    @Test
    fun `the window the calendar's pager uses holds every supported month`() {
        val window = MonthWindow.SUPPORTED

        assertEquals(SUPPORTED_FIRST_MONTH, window.firstMonth)
        assertEquals(SUPPORTED_LAST_MONTH, window.lastMonth)
        assertEquals(SUPPORTED_MONTH_COUNT, window.pageCount)
        assertEquals(0, window.pageForMonth(SUPPORTED_FIRST_MONTH))
        assertEquals(
            window.pageCount - 1,
            window.pageForMonth(SUPPORTED_LAST_MONTH),
        )
    }

    @Test
    fun `the pages of the calendar's window are the months of the domain, one for one`() {
        val window = MonthWindow.SUPPORTED

        val months = (0 until window.pageCount).map { window.monthForPage(it)!! }

        assertEquals(SUPPORTED_FIRST_MONTH, months.first())
        assertEquals(SUPPORTED_LAST_MONTH, months.last())
        months.zipWithNext { first, second ->
            assertEquals(1, second.monthIndex - first.monthIndex, "the months follow each other")
        }
    }

    @Test
    fun `the window the calendar's pager uses never changes its mind about a page`() {
        val window = MonthWindow.SUPPORTED
        val month = YearMonth(2026, Month.SEPTEMBER)
        val page = window.pageForMonth(month)!!

        // The same page, read again — the window holds still, so the page still holds
        // the month it held the first time.
        assertEquals(month, window.monthForPage(page))
        assertEquals(month, MonthWindow.SUPPORTED.monthForPage(page))
    }
}
