package com.singularity.todo.feature.attachments

import com.singularity.todo.core.ui.assertLocalizedPlural
import com.singularity.todo.core.ui.assertLocalizedPluralCounts
import com.singularity.todo.core.ui.assertLocalizedString
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The attachment viewer and the annotation panel are translated strings.
 *
 * The viewer's toolbar, its two ways out and the annotation form's labels come
 * from `Res.string`. The attachment's title, the extracted text and the note
 * the person wrote are their data and stay out of the bundle.
 *
 * @see com.singularity.todo.core.ui.assertLocalizedString
 */
@Tag("fast")
class AttachmentStringsResourceTest {
    @Test
    fun `every attachment label is defined, and translated for russian`() {
        LABELS.forEach { (key, english) -> assertLocalizedString(key, english) }
    }

    @Test
    fun `the annotation count is a plural in both locales`() {
        assertLocalizedPlural(
            key = "annotations_count",
            english =
                mapOf(
                    "one" to "Notes (%1\$d)",
                    "other" to "Notes (%1\$d)",
                ),
            russian =
                mapOf(
                    "one" to "Заметки (%1\$d)",
                    "few" to "Заметки (%1\$d)",
                    "many" to "Заметки (%1\$d)",
                    "other" to "Заметки (%1\$d)",
                ),
        )
    }

    @Test
    fun `the annotation title counts with the form its number takes`() {
        assertLocalizedPlural(
            key = "annotations_title",
            english =
                mapOf(
                    "one" to "Annotations (%1\$d)",
                    "other" to "Annotations (%1\$d)",
                ),
            russian =
                mapOf(
                    "one" to "Аннотация (%1\$d)",
                    "few" to "Аннотации (%1\$d)",
                    "many" to "Аннотаций (%1\$d)",
                    "other" to "Аннотации (%1\$d)",
                ),
        )
        assertLocalizedPluralCounts(
            key = "annotations_title",
            english =
                mapOf(
                    "one" to "Annotations (%1\$d)",
                    "other" to "Annotations (%1\$d)",
                ),
            russian =
                mapOf(
                    "one" to "Аннотация (%1\$d)",
                    "few" to "Аннотации (%1\$d)",
                    "many" to "Аннотаций (%1\$d)",
                    "other" to "Аннотации (%1\$d)",
                ),
            counts = listOf(0, 1, 2, 5, 21),
        )
    }

    private companion object {
        /** The labels the viewer and the annotation panel wear, and their English text. */
        val LABELS: List<Pair<String, String>> =
            listOf(
                "back" to "Back",
                "attachment_share" to "Share",
                "attachment_open_again" to "Open again",
                "attachment_no_handler" to "No installed app can open %1\$s.",
                "attachment_pass_to_another_app" to "You can pass it to another app instead.",
                "attachment_opening_in_another_app" to "Opening %1\$s in another app.",
                "annotations_empty" to "No annotations yet.",
                "annotations_label" to "Notes",
                "annotation_new" to "New annotation",
                "annotation_edit_title" to "Edit annotation",
                "annotation_text_changed" to "text changed",
                "annotation_no_note" to "(no note)",
                "annotation_start" to "Start",
                "annotation_end" to "End",
                "annotation_selected_text" to "Selected text",
                "annotation_note" to "Note",
                "action_edit" to "Edit",
                "action_delete" to "Delete",
                "action_save" to "Save",
                "action_cancel" to "Cancel",
            )
    }
}
