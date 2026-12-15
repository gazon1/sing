package com.singularity.todo.feature.nav

import com.singularity.todo.core.ui.assertLocalizedString
import com.singularity.todo.core.ui.bundleString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The destination names are real translated strings, not just resource keys.
 *
 * [NavigationLabelsTest] in commonTest proves the mapping is exhaustive. This
 * test reads the actual bundle values: a missing Russian translation, an
 * English fallback, or two destinations showing the same text would pass a
 * key-only check and fail here.
 */
@Tag("fast")
class NavigationLabelsResourceTest {
    private val destinations = DestinationKind.tabs + DestinationKind.menuEntries

    @Test
    fun `every destination has a non-blank english and russian name`() {
        destinations.forEach { dest ->
            val key = dest.titleRes().key
            val en = bundleString("values", key)
            val ru = bundleString("values-ru", key)

            assertTrue(en.isNotBlank(), "values/strings.xml must define `$key` for $dest")
            assertTrue(ru.isNotBlank(), "values-ru/strings.xml must define `$key` for $dest")
            assertTrue(
                ru != en || hasNoLatinLetters(en),
                "values-ru/strings.xml reuses the English name '$en' for `$key` ($dest); a Russian device would read English",
            )
            assertTrue(
                ru.any { it in '\u0410'..'\u044f' || it == '\u0401' || it == '\u0451' },
                "Russian `$key` name '$ru' for $dest has no Cyrillic",
            )
        }
    }

    @Test
    fun `destination display names are unique within each locale`() {
        assertUniqueNames("values")
        assertUniqueNames("values-ru")
    }

    @Test
    fun `menu and discard strings are localized with unchanged english copy`() {
        assertLocalizedString("menu", "Menu")
        assertLocalizedString("menu_profile_sync", "Profile & sync")
        assertLocalizedString("menu_quick_search", "Quick search")
        assertLocalizedString("menu_account", "Account")
        assertLocalizedString("menu_search_section", "Search")
        assertLocalizedString("menu_destinations", "Destinations")

        assertLocalizedString("saved", "Saved")
        assertLocalizedString("discard_changes_title", "Discard changes?")
        assertLocalizedString(
            "discard_changes_message",
            "You have unsaved changes. If you leave now, your changes will be lost.",
        )
        assertLocalizedString("discard_changes_discard", "Discard")
        assertLocalizedString("discard_changes_keep_editing", "Keep editing")
    }

    private fun assertUniqueNames(language: String) {
        val names = destinations.map { dest -> dest to bundleString(language, dest.titleRes().key) }
        val duplicates = names.groupBy({ it.second }, { it.first }).filterValues { it.size > 1 }
        assertEquals(
            emptyMap(),
            duplicates,
            "Duplicate destination display names in $language: ${duplicates.mapValues { entry ->
                entry.value.map { it::class.simpleName }
            }}",
        )
    }

    private fun hasNoLatinLetters(text: String): Boolean = text.none { it in 'A'..'Z' || it in 'a'..'z' }
}
