package com.singularity.todo.feature.projects.presentation.components

import com.singularity.todo.core.ui.assertLocalizedString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The project icon and colour pickers' labels are translated strings.
 *
 * The sheets' chrome — the title, the buttons, the search field and the icon's
 * spoken names — comes from `Res.string`. The emoji themselves are values the
 * user picks, and the colour names belong to the palette, so neither is in
 * this list.
 *
 * @see com.singularity.todo.core.ui.assertLocalizedString
 */
@Tag("fast")
class ProjectPickerStringsResourceTest {
    @Test
    fun `every picker label is defined, and translated for russian`() {
        LABELS.forEach { (key, english) -> assertLocalizedString(key, english) }
    }

    private companion object {
        /** The labels the icon and colour pickers wear, and their English text. */
        val LABELS: List<Pair<String, String>> =
            listOf(
                "project_icon_close" to "Close",
                "project_icon_title" to "Icon",
                "project_icon_none" to "None",
                "project_icon_recent" to "Recent",
                "project_icon_emoji" to "Emoji",
                "project_icon_custom" to "Custom emoji",
                "project_icon_add" to "Add",
                "project_icon_search" to "Search emoji",
                "project_icon_clear_search" to "Clear search",
                "project_icon_no_match" to "No emoji match \"%1\$s\"",
                "project_color_title" to "Color",
            )
    }
}
