@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.profile.presentation

import com.singularity.todo.test.helpers.assertContentDescriptionDisplayed
import com.singularity.todo.test.helpers.assertContentDescriptionNotExists
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import java.util.Locale
import kotlin.test.Test

/**
 * The colour swatches of a new profile are named, in the app's language.
 *
 * A swatch is a circle of colour and nothing else: it carries no text, so the
 * name of its colour is the only thing a screen reader can announce. The names
 * used to be English words written in the theme object, so a Russian app said
 * "Цвет Blue" — half in one language, half in the other. They are words of the
 * bundle now, and this test says what a reader hears in each language.
 *
 * The selected swatch says so as well: the colour's name and the fact that it
 * is the chosen one, so the state is announced and not only drawn.
 */
@Tag("slow")
@Tag("slow:compose")
class ProfileColorSwatchesTest {
    @Test
    fun `a swatch is announced by its colour name`() =
        runIsolatedComposeTest {
            setContent {
                ProfileColorSwatches(selectedIndex = 7, onSelect = {})
            }

            assertContentDescriptionDisplayed("Colour Blue")
            assertContentDescriptionDisplayed("Colour Red")
        }

    @Test
    fun `the chosen swatch is announced as chosen`() =
        runIsolatedComposeTest {
            setContent {
                ProfileColorSwatches(selectedIndex = 2, onSelect = {})
            }

            assertContentDescriptionDisplayed("Colour Red, selected")
            // Only the chosen swatch carries the selection: the others are named
            // and nothing more.
            assertContentDescriptionNotExists("Colour Blue, selected")
        }

    @Test
    fun `the colour names are in the app's language`() =
        runIsolatedComposeTest(locale = Locale.forLanguageTag("ru")) {
            setContent {
                ProfileColorSwatches(selectedIndex = 1, onSelect = {})
            }

            assertContentDescriptionDisplayed("Цвет Синий")
            assertContentDescriptionDisplayed("Цвет Зелёный, выбран")
            assertContentDescriptionNotExists("Colour Blue")
        }
}
