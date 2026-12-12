package com.singularity.todo.core.ui

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.parallel.Isolated
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The greeting the app says, in the app's language.
 *
 * The production localizer, not a fake: the question these tests answer is
 * whether the words the agenda shows are the bundle's words, in the language the
 * environment names. A fake would answer a different question — the one the
 * ViewModel test already asks, which is which hour produces which greeting.
 *
 * The process locale is pinned to English for the whole class, so the Russian
 * assertions below can only come from the environment: the words are Russian
 * while the process is English, which is the shape of the defect this closes —
 * a screen drawn in one language saying a word in another.
 *
 * ## Why the class is isolated
 *
 * `Locale.setDefault` is global state. The suite runs classes and methods
 * concurrently, so a test that changes the default locale without saying so
 * would race every other test in the JVM. See `DateCountPluralTest`, which
 * isolates itself for the same reason.
 */
@Tag("fast")
@Isolated
class GreetingLocalizerTest {
    @Test
    fun `the morning greeting is the Russian morning`() =
        withEnglishProcessLocale {
            assertEquals(
                "Доброе утро",
                localize(Greeting.Morning, "ru"),
                "a Russian morning is a Russian morning",
            )
        }

    @Test
    fun `the afternoon greeting is the Russian afternoon`() =
        withEnglishProcessLocale {
            assertEquals(
                "Добрый день",
                localize(Greeting.Afternoon, "ru"),
                "a Russian afternoon is a Russian afternoon",
            )
        }

    @Test
    fun `the evening greeting is the Russian evening`() =
        withEnglishProcessLocale {
            assertEquals(
                "Добрый вечер",
                localize(Greeting.Evening, "ru"),
                "a Russian evening is a Russian evening",
            )
        }

    @Test
    fun `the English greetings are the English bundle's`() =
        withEnglishProcessLocale {
            assertEquals("Good morning", localize(Greeting.Morning, "en"))
            assertEquals("Good afternoon", localize(Greeting.Afternoon, "en"))
            assertEquals("Good evening", localize(Greeting.Evening, "en"))
        }

    /** The words of [greeting], read in the environment of [language]. */
    private suspend fun localize(
        greeting: Greeting,
        language: String,
    ): String = BundleGreetingLocalizer.localize(greeting, resourceEnvironmentOf(language))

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
}
