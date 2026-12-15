package com.singularity.todo.core.ui

import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.getPluralString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Isolated
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.note_char_count
import singularity_todo.shared.generated.resources.note_word_count
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The word and character counts of a note are plural resources.
 *
 * They were plain strings with a number in them, so the Russian bundle said
 * "5 слов" and "2 слов" alike — the second of which is not Russian. The rule
 * that decides which form a count takes belongs to the bundle, so the app must
 * not re-implement it in Kotlin: the plural resource holds the forms and the
 * resource reader picks between them.
 *
 * The locale is set per test rather than read from the machine, so the
 * assertions say what each language writes rather than what the box that runs
 * them happens to be set to.
 *
 * ## Why the class is isolated
 *
 * `Locale.setDefault` is global state, and the suite runs classes concurrently —
 * a test that changes the default locale without saying so would race every
 * other test in the JVM.
 */
@Tag("fast")
@Isolated
class NoteCountsPluralTest {
    @Test
    fun englishCountsWordsAndCharacters() =
        withLocale("en") {
            assertEquals("1 word", words(1))
            assertEquals("2 words", words(2))
            assertEquals("0 words", words(0))
            assertEquals("21 words", words(21))

            assertEquals("1 char", chars(1))
            assertEquals("2 chars", chars(2))
            assertEquals("21 chars", chars(21))
        }

    /** Russian has four forms, and the boundaries between them are the ones a hand-written rule gets wrong. */
    @Test
    fun russianCountsWordsAndCharactersByItsOwnRules() =
        withLocale("ru") {
            assertEquals("1 слово", words(1))
            assertEquals("2 слова", words(2))
            assertEquals("4 слова", words(4))
            assertEquals("5 слов", words(5))
            assertEquals("11 слов", words(11))
            assertEquals("21 слово", words(21))
            assertEquals("0 слов", words(0))

            assertEquals("1 символ", chars(1))
            assertEquals("2 символа", chars(2))
            assertEquals("4 символа", chars(4))
            assertEquals("5 символов", chars(5))
            assertEquals("11 символов", chars(11))
            assertEquals("21 символ", chars(21))
            assertEquals("0 символов", chars(0))
        }

    /** The count the chip shows is the count it was given. */
    @Test
    fun theCountIsSaidAsItIsCounted() =
        withLocale("ru") {
            (0..25).forEach { count ->
                assertTrue(
                    words(count).startsWith(count.toString()),
                    "word count " + count + " was said as " + words(count),
                )
                assertTrue(
                    chars(count).startsWith(count.toString()),
                    "character count " + count + " was said as " + chars(count),
                )
            }
        }

    /** The bundle holds the forms the resource reader picks between. */
    @Test
    fun theBundleHoldsEveryRussianForm() {
        assertEquals("1 слово", bundlePlural("values-ru", "note_word_count", "one", 1))
        assertEquals("2 слова", bundlePlural("values-ru", "note_word_count", "few", 2))
        assertEquals("5 слов", bundlePlural("values-ru", "note_word_count", "many", 5))
        assertEquals("1 word", bundlePlural("values", "note_word_count", "one", 1))
        assertEquals("2 words", bundlePlural("values", "note_word_count", "other", 2))

        assertEquals("1 символ", bundlePlural("values-ru", "note_char_count", "one", 1))
        assertEquals("2 символа", bundlePlural("values-ru", "note_char_count", "few", 2))
        assertEquals("5 символов", bundlePlural("values-ru", "note_char_count", "many", 5))
        assertEquals("1 char", bundlePlural("values", "note_char_count", "one", 1))
        assertEquals("2 chars", bundlePlural("values", "note_char_count", "other", 2))
    }

    /** The word count as the plural resource writes it. */
    private suspend fun words(count: Int): String = getPluralString(Res.plurals.note_word_count, count, count)

    /** The character count as the plural resource writes it. */
    private suspend fun chars(count: Int): String = getPluralString(Res.plurals.note_char_count, count, count)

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
