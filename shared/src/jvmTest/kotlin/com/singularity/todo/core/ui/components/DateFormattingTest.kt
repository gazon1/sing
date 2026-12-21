package com.singularity.todo.core.ui.components

import com.singularity.todo.core.ui.bundleDateLabels
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The date labels of the two bundles, read as the bundle holds them.
 *
 * The production labels are read from the resource bundle by a composable, so
 * the only way to know what a Russian device reads is to read the bundle the
 * way the production code reads it. The words and the word order are the
 * bundle's business — a language that writes its dates the other way round
 * writes its own pattern — and these tests say what each bundle produces.
 */
@Tag("fast")
class DateFormattingTest {
    private val english = bundleDateLabels("values")
    private val russian = bundleDateLabels("values-ru")

    // ─── The fixtures and the bundles must agree ────────────────────────────────

    /**
     * The common-test fixtures are hand-written; the bundles are the truth.
     * A fixture that drifts from its bundle would make every other test in
     * this file a lie, so the two are compared rather than trusted.
     */
    @Test
    fun theEnglishFixtureIsTheEnglishBundle() {
        assertEquals(englishDateLabels(), english)
    }

    @Test
    fun theRussianFixtureIsTheRussianBundle() {
        assertEquals(russianDateLabels(), russian)
    }

    // ─── English ────────────────────────────────────────────────────────────────

    @Test
    fun englishReadsADueDateTheWayTheAgendaListReadsIt() {
        assertEquals("Sat, 05 Sep 2026", english.dueDate(LocalDate(2026, 9, 5)))
    }

    @Test
    fun englishReadsADueDateWithItsTime() {
        val date = LocalDate(2026, 10, 30)
        assertEquals("Fri, 30 Oct 2026", english.dueDateWithTime(date, null))
        assertEquals("Fri, 30 Oct 2026 14:30", english.dueDateWithTime(date, LocalTime(14, 30)))
    }

    /**
     * A time that carries seconds must show them: a time that lost five
     * seconds on the way to the screen is a time the user did not set.
     */
    @Test
    fun englishKeepsTheSecondsOfATime() {
        val date = LocalDate(2026, 10, 30)
        assertEquals(
            "Fri, 30 Oct 2026 14:30:05",
            english.dueDateWithTime(date, LocalTime(14, 30, 5)),
        )
    }

    @Test
    fun englishReadsAShortDate() {
        assertEquals("30 Oct", english.shortDate(LocalDate(2026, 10, 30)))
        assertEquals("30 Oct 2026", english.shortDateWithYear(LocalDate(2026, 10, 30)))
    }

    @Test
    fun englishNamesAMonthInFull() {
        assertEquals("October 2026", english.monthYear(LocalDate(2026, 10, 5)))
        assertEquals("January 2026", english.monthYear(LocalDate(2026, 1, 1)))
        assertEquals("December 2026", english.monthYear(LocalDate(2026, 12, 31)))
    }

    @Test
    fun englishListsTheWeekdayHeadersFromMonday() {
        assertEquals(
            listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"),
            english.weekdayHeaders,
        )
    }

    @Test
    fun englishListsSeveralDatesOnOneRow() {
        assertEquals(
            "12 Oct, 17 Oct, 03 Nov",
            english.dateList(listOf(LocalDate(2026, 10, 12), LocalDate(2026, 10, 17), LocalDate(2026, 11, 3))),
        )
    }

    /**
     * The chip says the three days it can name and falls back to a date for
     * the rest — and the fallback is a date in the app's language, not the raw
     * ISO date the chip used to print.
     */
    @Test
    fun englishNamesTheDaysAroundToday() {
        val today = LocalDate(2026, 9, 7)
        assertEquals("Today", english.dueChip(today, null, today)?.text)
        assertEquals("Tomorrow, 14:00", english.dueChip(today.plus(1, DateTimeUnit.DAY), "14:00", today)?.text)
        assertEquals("Yesterday", english.dueChip(today.minus(1, DateTimeUnit.DAY), null, today)?.text)
        assertEquals("14 Sep 2026", english.dueChip(LocalDate(2026, 9, 14), null, today)?.text)
    }

    @Test
    fun englishHasNoChipForATaskWithoutADueDate() {
        assertNull(english.dueChip(null, "09:00", LocalDate(2026, 9, 7)))
    }

    // ─── Russian ────────────────────────────────────────────────────────────────

    @Test
    fun russianReadsADueDateTheWayTheAgendaListReadsIt() {
        assertEquals("Сб, 05 сен 2026", russian.dueDate(LocalDate(2026, 9, 5)))
    }

    @Test
    fun russianReadsADueDateWithItsTime() {
        val date = LocalDate(2026, 10, 30)
        assertEquals("Пт, 30 окт 2026", russian.dueDateWithTime(date, null))
        assertEquals("Пт, 30 окт 2026 14:30", russian.dueDateWithTime(date, LocalTime(14, 30)))
        assertEquals("Пт, 30 окт 2026 14:30:05", russian.dueDateWithTime(date, LocalTime(14, 30, 5)))
    }

    @Test
    fun russianReadsAShortDate() {
        assertEquals("30 окт", russian.shortDate(LocalDate(2026, 10, 30)))
        assertEquals("30 окт 2026", russian.shortDateWithYear(LocalDate(2026, 10, 30)))
    }

    @Test
    fun russianNamesAMonthInFull() {
        assertEquals("Октябрь 2026", russian.monthYear(LocalDate(2026, 10, 5)))
        assertEquals("Январь 2026", russian.monthYear(LocalDate(2026, 1, 1)))
        assertEquals("Декабрь 2026", russian.monthYear(LocalDate(2026, 12, 31)))
    }

    @Test
    fun russianListsTheWeekdayHeadersFromMonday() {
        assertEquals(
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"),
            russian.weekdayHeaders,
        )
    }

    @Test
    fun russianListsSeveralDatesOnOneRow() {
        assertEquals(
            "12 окт, 17 окт, 03 ноя",
            russian.dateList(listOf(LocalDate(2026, 10, 12), LocalDate(2026, 10, 17), LocalDate(2026, 11, 3))),
        )
    }

    @Test
    fun russianNamesTheDaysAroundToday() {
        val today = LocalDate(2026, 9, 7)
        assertEquals("Сегодня", russian.dueChip(today, null, today)?.text)
        assertEquals("Завтра, 14:00", russian.dueChip(today.plus(1, DateTimeUnit.DAY), "14:00", today)?.text)
        assertEquals("Вчера", russian.dueChip(today.minus(1, DateTimeUnit.DAY), null, today)?.text)
        assertEquals("14 сен 2026", russian.dueChip(LocalDate(2026, 9, 14), null, today)?.text)
    }

    // ─── The year boundary ──────────────────────────────────────────────────────

    /**
     * The last day of a year belongs to that year and the first day of the
     * next one to that one: a date that crosses the boundary must not borrow
     * the year of its neighbour.
     */
    @Test
    fun aDateKeepsItsOwnYearAtTheBoundary() {
        assertEquals("Wed, 31 Dec 2025", english.dueDate(LocalDate(2025, 12, 31)))
        assertEquals("Thu, 01 Jan 2026", english.dueDate(LocalDate(2026, 1, 1)))
        assertEquals("Ср, 31 дек 2025", russian.dueDate(LocalDate(2025, 12, 31)))
        assertEquals("Чт, 01 янв 2026", russian.dueDate(LocalDate(2026, 1, 1)))
    }

    /**
     * The names run in a fixed order, and the formatter reads them by
     * position: a month added to the calendar must not shift the others.
     */
    @Test
    fun everyMonthAndWeekdayHasAName() {
        assertEquals(12, english.shortMonths.size)
        assertEquals(12, english.fullMonths.size)
        assertEquals(7, english.shortWeekdays.size)
        assertEquals(12, russian.shortMonths.size)
        assertEquals(12, russian.fullMonths.size)
        assertEquals(7, russian.shortWeekdays.size)
    }
}
