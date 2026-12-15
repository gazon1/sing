package com.singularity.todo.core.ui

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The eight colours a profile may wear have names, and the names are words of
 * the bundle.
 *
 * A colour swatch carries no text, so its name is the only thing a screen
 * reader can announce — and it used to be a hardcoded English string in the
 * theme object, which meant a Russian app announced "Цвет Blue". The name is
 * now a resource, and this test says what each language calls each colour.
 *
 * The test is a claim about the **bundle** — the composable can only be as
 * translated as the resources behind it — so it reads the bundle the way the
 * production code reads it. The Compose UI test that proves the swatch is
 * announced with these names lives in the desktop module.
 */
@Tag("fast")
class ProfileColorNamesTest {
    @Test
    fun everyColourHasAnEnglishName() {
        assertEquals("Blue", bundleString("values", "profile_color_blue"))
        assertEquals("Green", bundleString("values", "profile_color_green"))
        assertEquals("Red", bundleString("values", "profile_color_red"))
        assertEquals("Orange", bundleString("values", "profile_color_orange"))
        assertEquals("Purple", bundleString("values", "profile_color_purple"))
        assertEquals("Cyan", bundleString("values", "profile_color_cyan"))
        assertEquals("Pink", bundleString("values", "profile_color_pink"))
        assertEquals("Grey", bundleString("values", "profile_color_grey"))
        assertEquals("Custom", bundleString("values", "profile_color_custom"))
    }

    @Test
    fun everyColourHasARussianName() {
        assertEquals("Синий", bundleString("values-ru", "profile_color_blue"))
        assertEquals("Зелёный", bundleString("values-ru", "profile_color_green"))
        assertEquals("Красный", bundleString("values-ru", "profile_color_red"))
        assertEquals("Оранжевый", bundleString("values-ru", "profile_color_orange"))
        assertEquals("Фиолетовый", bundleString("values-ru", "profile_color_purple"))
        assertEquals("Голубой", bundleString("values-ru", "profile_color_cyan"))
        assertEquals("Розовый", bundleString("values-ru", "profile_color_pink"))
        assertEquals("Серый", bundleString("values-ru", "profile_color_grey"))
        assertEquals("Другой", bundleString("values-ru", "profile_color_custom"))
    }

    /** The Russian name of a colour is not the English one wearing a Russian hat. */
    @Test
    fun theRussianNamesAreNotTheEnglishOnes() {
        val keys =
            listOf(
                "profile_color_blue",
                "profile_color_green",
                "profile_color_red",
                "profile_color_orange",
                "profile_color_purple",
                "profile_color_cyan",
                "profile_color_pink",
                "profile_color_grey",
                "profile_color_custom",
            )
        keys.forEach { key ->
            val english = bundleString("values", key)
            val russian = bundleString("values-ru", key)
            assertTrue(russian.isNotEmpty(), key + " has no Russian text")
            assertTrue(english != russian, key + " says the same thing in both languages")
        }
    }

    /** The template the name goes into is the one the screen reads. */
    @Test
    fun theColourTemplateIsInBothBundles() {
        assertEquals("Colour %1\$s", bundleString("values", "profile_color"))
        assertTrue(bundleString("values-ru", "profile_color").isNotEmpty())
        assertTrue(bundleString("values", "profile_color_selected").isNotEmpty())
        assertTrue(bundleString("values-ru", "profile_color_selected").isNotEmpty())
    }
}
