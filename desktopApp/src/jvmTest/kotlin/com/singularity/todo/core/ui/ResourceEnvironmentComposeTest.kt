@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.core.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.onAllNodesWithText
import com.singularity.todo.core.ui.components.DateLabels
import com.singularity.todo.core.ui.components.rememberDateLabels
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.datetime.LocalDate
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The words the app shows are the words of the environment it composes in.
 *
 * The unit tests in `:shared` read the bundles as files: they say what each
 * bundle holds. They cannot say what a screen shows, because a screen shows
 * what the *resource environment* resolves — and the environment is the
 * composition's own, not a file.
 *
 * That is what this file is about. The dates the agenda draws are read by
 * `rememberDateLabels()`, and the greeting the agenda says is read by the
 * production localizer. Both are said in the environment the composition is in,
 * and both follow it when it changes.
 */
@Tag("fast")
class ResourceEnvironmentComposeTest {
    /** The date the assertions name — a Saturday in September 2026. */
    private val saturday = LocalDate(2026, 9, 5)

    @Test
    fun `the English environment says the dates in English`() =
        runIsolatedComposeTest {
            var labels: DateLabels? = null
            setContent { labels = rememberDateLabels() }
            waitForIdle()

            assertEquals("Sat, 05 Sep 2026", labels?.dueDate(saturday))
        }

    @Test
    fun `the Russian environment says the dates in Russian`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            var labels: DateLabels? = null
            setContent { labels = rememberDateLabels() }
            waitForIdle()

            assertEquals("Сб, 05 сен 2026", labels?.dueDate(saturday))
        }

    /**
     * The words of a running composition follow the language.
     *
     * The environment is the composition's, and the composition's environment
     * follows the platform's locale. A screen that read the words once, at
     * startup, would go on saying the old language after the language changed.
     *
     * Nothing is recreated here: the composition runs again, and the words it
     * draws are read again in the environment that is in force now. The screen
     * that is running is the screen that changes its language.
     */
    @Test
    fun `the words of a running composition follow the language`() =
        runIsolatedComposeTest {
            val version = mutableStateOf(0)
            var labels: DateLabels? = null
            setContent {
                // Reading the version is what makes the composition run again
                // when the language changes: the words are read in the
                // composition, and a composition that does not run again does
                // not see the new locale.
                Text(version.value.toString())
                labels = rememberDateLabels()
            }
            waitForIdle()
            assertEquals("Sat, 05 Sep 2026", labels?.dueDate(saturday))

            // The locale is put back in a finally: a failed assertion must not
            // leave the JVM speaking Russian for the tests that follow.
            val original = Locale.getDefault()
            try {
                Locale.setDefault(Locale.forLanguageTag("ru"))
                version.value = 1
                waitForIdle()
                assertEquals("Сб, 05 сен 2026", labels?.dueDate(saturday))

                Locale.setDefault(Locale.forLanguageTag("en"))
                version.value = 2
                waitForIdle()
                assertEquals("Sat, 05 Sep 2026", labels?.dueDate(saturday))
            } finally {
                Locale.setDefault(original)
            }
        }

    /**
     * The words are read again when the composition is made anew.
     *
     * This is the other half of the test above: the composition is thrown away
     * and made again, and the words are read in the language that is in force
     * now. It is what a screen that is recreated after a configuration change
     * does — and it is a different thing from the running screen above, which
     * is not recreated at all.
     */
    @Test
    fun `the words are read again when the composition is made anew`() =
        runIsolatedComposeTest {
            val version = mutableStateOf(0)
            var labels: DateLabels? = null
            setContent {
                // `key` throws the remembered values away when the version
                // changes, so the labels are read again — in the environment the
                // composition is in *now*, not the one it was in before.
                key(version.value) {
                    labels = rememberDateLabels()
                }
            }
            waitForIdle()
            assertEquals("Sat, 05 Sep 2026", labels?.dueDate(saturday))

            val original = Locale.getDefault()
            try {
                Locale.setDefault(Locale.forLanguageTag("ru"))
                version.value = 1
                waitForIdle()
                assertEquals("Сб, 05 сен 2026", labels?.dueDate(saturday))
            } finally {
                Locale.setDefault(original)
            }
        }

    /**
     * The greeting is said in the environment's language too.
     *
     * The greeting is the one sentence the app says, so it is the one place a
     * mismatch between the screen's language and the words would show. The
     * production localizer reads the bundle in the environment it is given; the
     * screen gives it the composition's environment.
     */
    @Test
    fun `the greeting is said in the environment's language`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent { GreetingText() }
            waitUntil { onAllNodesWithText("Добрый день").fetchSemanticsNodes().isNotEmpty() }

            assertTextDisplayed("Добрый день")
        }

    /**
     * The greeting the app says, read in the composition's own environment.
     *
     * The words are read off the composition, so the greeting is said in the
     * language the rest of the screen is drawn in.
     */
    @Composable
    private fun GreetingText() {
        val environment = rememberAppResourceEnvironment()
        val greeting by produceState("", environment) {
            value = BundleGreetingLocalizer.localize(Greeting.Afternoon, environment)
        }
        Text(greeting)
    }
}
