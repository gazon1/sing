package com.singularity.todo.feature.tags.presentation.screen

import com.singularity.todo.core.ui.assertLocalizedString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The tag-group screen's labels are translated strings, and not literals.
 *
 * The screen's copy is the bundle's: the delete confirmation, the buttons and
 * the icon's spoken name all come from `Res.string`, so what a device shows is
 * whatever the bundle for its language holds. The group's own name is the
 * user's data and stays out of the bundle — this test says so by not naming it.
 *
 * @see com.singularity.todo.core.ui.assertLocalizedString
 */
@Tag("fast")
class TagGroupsStringsResourceTest {
    @Test
    fun `every tag-group label is defined, and translated for russian`() {
        LABELS.forEach { (key, english) -> assertLocalizedString(key, english) }
    }

    private companion object {
        /** The labels the tag-group screen wears, and their English text. */
        val LABELS: List<Pair<String, String>> =
            listOf(
                "tag_groups_empty" to "No tag groups yet",
                "tag_group_delete_description" to "Delete tag group",
                "tag_group_delete_title" to "Delete tag group?",
                "tag_group_delete_message" to
                    "Tags in this group will be ungrouped. The tags themselves are kept.",
                "action_delete" to "Delete",
                "action_cancel" to "Cancel",
            )
    }
}
