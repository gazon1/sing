package com.singularity.todo.core.ui

import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getPluralString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Isolated
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.date_count
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The count of dates is a plural resource, not a branch on `count == 1`.
 *
 * The branch was English-only: one date was "1 date" and every other count
 * was "N dates", so a Russian user read "2 dates" where the app means
 * "2 даты". The rule that decides which of those a count takes is the
 * resource's — Russian has four forms and the app must not re-implement them
 * in Kotlin.
 *
 * The locale is set per test rather than read from the machine, so the
 * assertions say what each language writes rather than what the box that runs
 * them happens to be set to.
 *
 * ## Why the class is isolated
 *
 * `Locale.setDefault` is global state. The suite runs classes and methods
 * concurrently, so a test that changes the default locale without saying so
 * would race every other test in the JVM — and would fail at random rather than
 * for a reason.
 */
@Tag("fast")
@Isolated
class DateCountPluralTest {
    @Test
    fun englishCountsOneDateAlone() =
        withLocale("en") {
            assertEquals("1 date", plural(1))
        }

    @Test
    fun englishCountsSeveralDatesTogether() =
        withLocale("en") {
            assertEquals("2 dates", plural(2))
            assertEquals("21 dates", plural(21))
        }

    /** Zero is a count too, and it takes the plural form in English. */
    @Test
    fun englishCountsNoDates() =
        withLocale("en") {
            assertEquals("0 dates", plural(0))
        }

    /**
     * Russian has four forms, and the boundaries between them are the ones a
     * hand-written rule gets wrong: one is alone, two to four are few, and
     * five and more are many — except the teens, which take the few form.
     */
    @Test
    fun russianCountsDatesByItsOwnRules() =
        withLocale("ru") {
            assertEquals("1 дата", plural(1))
            assertEquals("2 даты", plural(2))
            assertEquals("4 даты", plural(4))
            assertEquals("5 дат", plural(5))
            assertEquals("11 дат", plural(11))
            assertEquals("21 дата", plural(21))
        }

    @Test
    fun russianCountsNoDates() =
        withLocale("ru") {
            assertEquals("0 дат", plural(0))
        }

    /**
     * The count is said in the language of the environment it is read in.
     *
     * The undo notification is built when the event arrives, off the
     * composition, so it reads the plural resource with an environment it is
     * given — the composition's. Here the process speaks English and the
     * environment says Russian: the count must be Russian. A notification that
     * read the process's locale would say "2 dates" on a Russian screen.
     */
    @Test
    fun theCountIsSaidInTheLanguageOfTheEnvironment() =
        withEnglishProcessLocale {
            assertEquals("2 даты", pluralIn(2, "ru"))
            assertEquals("1 дата", pluralIn(1, "ru"))
            assertEquals("5 дат", pluralIn(5, "ru"))
            assertEquals("2 dates", pluralIn(2, "en"))
        }

    /** The bundle holds the forms the resource reader picks between. */
    @Test
    fun theBundleHoldsEveryRussianForm() {
        assertEquals("1 дата", bundlePlural("values-ru", "date_count", "one", 1))
        assertEquals("2 даты", bundlePlural("values-ru", "date_count", "few", 2))
        assertEquals("5 дат", bundlePlural("values-ru", "date_count", "many", 5))
        assertEquals("1 date", bundlePlural("values", "date_count", "one", 1))
        assertEquals("2 dates", bundlePlural("values", "date_count", "other", 2))
    }

    /** The count as the plural resource writes it. */
    private suspend fun plural(count: Int): String = getPluralString(Res.plurals.date_count, count, count)

    /** The count as the plural resource writes it in the environment of [language]. */
    private suspend fun pluralIn(
        count: Int,
        language: String,
    ): String = getPluralString(resourceEnvironmentOf(language), Res.plurals.date_count, count, count)

    /** Runs [block] with the process speaking English, and puts the old one back. */
    private fun withEnglishProcessLocale(block: suspend () -> Unit) {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.ENGLISH)
            runTest { block() }
        } finally {
            Locale.setDefault(previous)
        }
    }

    /** Runs [block] with [language] as the device locale, and puts the old one back. */
    private fun withLocale(
        language: String,
        block: suspend () -> Unit,
    ) {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag(language))
            runTest { block() }
        } finally {
            Locale.setDefault(previous)
        }
    }
}
