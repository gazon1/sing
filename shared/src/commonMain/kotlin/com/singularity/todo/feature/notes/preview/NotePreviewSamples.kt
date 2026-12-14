@file:Suppress("MemberVisibilityCanBePrivate")

package com.singularity.todo.feature.notes.preview

import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.preview.PreviewFixtures

/**
 * The sample data the Notes previews draw.
 *
 * The builders live with the feature whose types they name, so a preview of
 * notes depends on the note samples and not on a list of every other feature's
 * builders as well.
 */
internal object NotePreviewSamples {
    /** A note with a body in both markdown and HTML. */
    fun note(
        id: String = "n1",
        title: String = "Ideas",
        body: String = "Hello **markdown**",
    ): Note =
        Note(
            id = NoteId(id),
            userId = PreviewFixtures.userId,
            title = title,
            bodyMarkdown = body,
            bodyHtml = "<p>Hello <strong>markdown</strong></p>",
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
        )

    /** Note in a folder (non-leaf). */
    fun folderNote(
        id: String = "n2",
        title: String = "Work",
    ): Note =
        Note(
            id = NoteId(id),
            userId = PreviewFixtures.userId,
            title = title,
            bodyMarkdown = null,
            bodyHtml = null,
            isFolder = true,
            parentNoteId = null,
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
        )

    /** Archived note (soft-deleted, visible in archive). */
    fun archivedNote(
        id: String = "n3",
        title: String = "Old Note",
        body: String = "This note was archived.",
    ): Note =
        Note(
            id = NoteId(id),
            userId = PreviewFixtures.userId,
            title = title,
            bodyMarkdown = body,
            bodyHtml = "<p>This note was archived.</p>",
            createdAt = PreviewFixtures.now,
            updatedAt = PreviewFixtures.now,
            archivedAt = PreviewFixtures.now,
        )
}
