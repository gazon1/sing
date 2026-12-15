package com.singularity.todo.feature.search.presentation

import com.singularity.todo.core.ui.assertLocalizedString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The saved-search dialogs and the search-mode switch are translated strings.
 *
 * The dialog's own copy and the switch's labels come from `Res.string`; the
 * name the user typed is their data and stays out of the bundle.
 *
 * @see com.singularity.todo.core.ui.assertLocalizedString
 */
@Tag("fast")
class SearchStringsResourceTest {
    @Test
    fun `every search label is defined, and translated for russian`() {
        LABELS.forEach { (key, english) -> assertLocalizedString(key, english) }
    }

    private companion object {
        /** The labels the search surfaces wear, and their English text. */
        val LABELS: List<Pair<String, String>> =
            listOf(
                "search_save_title" to "Save Search",
                "search_rename_title" to "Rename Search",
                "search_name_label" to "Search name",
                "action_save" to "Save",
                "search_rename_action" to "Rename",
                "action_cancel" to "Cancel",
                "search_mode_word" to "Word",
                "search_mode_contains" to "Contains",
                "search_mode_contains_note" to
                    "Contains mode reads every record — slower than the word search.",
            )
    }
}
