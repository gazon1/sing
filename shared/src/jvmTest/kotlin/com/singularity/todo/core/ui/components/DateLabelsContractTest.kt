package com.singularity.todo.core.ui.components

import com.singularity.todo.arch.SourceScan
import com.singularity.todo.core.ui.bundleArray
import com.singularity.todo.core.ui.bundleDateLabels
import com.singularity.todo.core.ui.bundleString
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The contract the date words are held to.
 *
 * The bundle is a set of promises: a pattern the formatter must use, an array
 * the formatter reads by position, a word the screen says. This file holds the
 * promises that a bundle cannot hold about itself — that production code reads
 * the resources at all, that the month array and the weekday array have not
 * been swapped for one another, and that both languages carry the same keys.
 *
 * The bundles' own contents are covered by `DateFormattingTest`; this is the
 * other half — the contract between the bundle and the code that reads it.
 */
@Tag("fast")
class DateLabelsContractTest {
    private val english = bundleDateLabels("values")
    private val russian = bundleDateLabels("values-ru")

    /**
     * The resources this change moved into the bundle.
     *
     * Every one of them is a promise the production code makes to the bundle: a
     * key that nothing reads is a key the app carries and never says.
     */
    private val dateResources =
        listOf(
            "date_pattern_due",
            "date_pattern_due_time",
            "date_pattern_short",
            "date_pattern_short_year",
            "date_pattern_month_year",
            "date_pattern_chip_time",
            "date_list_separator",
            "date_today",
            "date_tomorrow",
            "date_yesterday",
            "month_short",
            "month_full",
            "weekday_short",
        )

    // ─── Every pattern is read by production code ───────────────────────────────

    /**
     * A pattern nothing reads is a word the app does not say.
     *
     * The patterns moved out of the formatter and into the bundle; a formatter
     * that kept a private copy of one of them would leave the bundle's copy
     * unused, and the translation would be the one nobody sees.
     */
    @Test
    fun everyDateResourceIsReadByProductionCode() {
        val sources = SourceScan.productionSources.joinToString("\n") { it.text }
        dateResources.forEach { key ->
            val used = Regex("\\b" + Regex.escape(key) + "\\b").containsMatchIn(sources)
            assertTrue(used, "$key is in the bundle but no production code reads it")
        }
    }

    // ─── The month array and the weekday array are not swapped ──────────────────

    /**
     * A weekday is not a month.
     *
     * The two arrays are read by position, so an array that holds the other's
     * words is a bundle that means another thing: a date that says its weekday
     * twice. The check is by content, not by position, because the positions are
     * what the formatter relies on and the content is what a swap changes.
     */
    @Test
    fun aWeekdayIsNotAMonth() {
        listOf(english to "English", russian to "Russian").forEach { (labels, language) ->
            labels.shortWeekdays.forEach { weekday ->
                assertFalse(
                    labels.shortMonths.any { it.equals(weekday, ignoreCase = true) },
                    "the $language weekday array holds the month name $weekday",
                )
                assertFalse(
                    labels.fullMonths.any { it.equals(weekday, ignoreCase = true) },
                    "the $language weekday array holds the month name $weekday",
                )
            }
        }
    }

    /**
     * The date says its weekday first and its month after.
     *
     * The pattern's order and the arrays' order have to agree: a weekday
     * swapped with a month produces a date that reads as a word and a word.
     */
    @Test
    fun aDateSaysItsWeekdayFirstAndItsMonthAfter() {
        listOf(english to "English", russian to "Russian").forEach { (labels, language) ->
            val date = LocalDate(2026, 9, 5)
            val weekday = labels.shortWeekdays[date.dayOfWeek.ordinal]
            val month = labels.shortMonths[date.month.ordinal]
            val said = labels.dueDate(date)

            assertTrue(
                said.startsWith(weekday),
                "the $language date does not start with the weekday $weekday",
            )
            assertTrue(
                said.contains(month),
                "the $language date does not name the month $month",
            )
            assertFalse(
                said.startsWith(month),
                "the $language date starts with the month $month — the arrays are swapped",
            )
        }
    }

    // ─── Every month has its name ───────────────────────────────────────────────

    /**
     * `monthName` names the month it is asked for.
     *
     * The recurrence sentence and the recurrence picker both ask for a month
     * by number, so a name that is off by one position is a calendar that is
     * off by one month.
     */
    @Test
    fun everyMonthIsNamedByItsOwnIndex() {
        listOf(english to "English", russian to "Russian").forEach { (labels, language) ->
            (1..12).forEach { month ->
                assertEquals(
                    labels.shortMonths[month - 1],
                    labels.monthName(month),
                    "the $language month $month is not named by its own index",
                )
                assertTrue(
                    labels.monthName(month).isNotBlank(),
                    "the $language month $month has no name",
                )
            }
        }
    }

    /**
     * The two languages do not say the same thing.
     *
     * A Russian bundle that is a copy of the English one would pass every
     * parity check there is — the keys are all there — while saying nothing in
     * Russian. The names have to differ.
     */
    @Test
    fun theTwoLanguagesDoNotSayTheSameThing() {
        assertFalse(
            english.shortMonths == russian.shortMonths,
            "the two bundles hold the same month names",
        )
        assertFalse(
            english.shortWeekdays == russian.shortWeekdays,
            "the two bundles hold the same weekday names",
        )
    }

    // ─── Both bundles carry the resources ───────────────────────────────────────

    /**
     * Every resource is in both bundles, and neither of them is empty.
     *
     * A key in one bundle and not the other shows the default language where a
     * translated one was meant to be; an empty value shows nothing at all.
     */
    @Test
    fun bothBundlesCarryEveryDateResource() {
        listOf("values" to "English", "values-ru" to "Russian").forEach { (language, name) ->
            listOf(
                "date_pattern_due",
                "date_pattern_due_time",
                "date_pattern_short",
                "date_pattern_short_year",
                "date_pattern_month_year",
                "date_pattern_chip_time",
                "date_list_separator",
                "date_today",
                "date_tomorrow",
                "date_yesterday",
            ).forEach { key ->
                assertTrue(
                    bundleString(language, key).isNotBlank(),
                    "the $name bundle has no $key",
                )
            }
            assertEquals(12, bundleArray(language, "month_short").size, "the $name bundle's months")
            assertEquals(12, bundleArray(language, "month_full").size, "the $name bundle's full months")
            assertEquals(7, bundleArray(language, "weekday_short").size, "the $name bundle's weekdays")
        }
    }
}
