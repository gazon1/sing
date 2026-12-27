package com.singularity.todo.feature.notes.domain.logic

import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.domain.model.NoteBody

/**
 * The text a note hands to the platform's share.
 *
 * ## What is in it
 *
 * The title, and the body under it when the note has one. The body is taken as the
 * markdown when the note still has it — that is what the user wrote — and as the
 * plain text of the rich body otherwise, because a receiving app is not going to
 * render the markup for the user.
 *
 * A note without a body shares its title alone; a note without a title shares its
 * body alone. Neither is padded with an empty line the user did not write.
 */
object NoteShareText {
    /**
     * The text of [note]: its title, and its body under it when it has one.
     */
    fun of(note: Note): String {
        val title = note.title.trim()
        val body =
            note.bodyMarkdown
                ?.trim()
                .orEmpty()
                .ifEmpty { note.bodyText() }
        return when {
            title.isEmpty() -> body
            body.isEmpty() -> title
            else -> "$title\n\n$body"
        }
    }

    /** The body of the note as plain text: the markdown, or the rich body read. */
    private fun Note.bodyText(): String = bodyHtml?.let { NoteBody(it).plainText.trim() }.orEmpty()
}
