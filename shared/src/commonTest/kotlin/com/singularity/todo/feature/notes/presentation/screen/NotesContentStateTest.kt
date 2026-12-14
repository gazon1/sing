package com.singularity.todo.feature.notes.presentation.screen

import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.ui.components.ContentState
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteFilter
import com.singularity.todo.feature.notes.NoteSortOrder
import com.singularity.todo.feature.notes.NotesListState
import com.singularity.todo.feature.notes.NotesUiState
import com.singularity.todo.feature.notes.preview.NotePreviewSamples
import kotlinx.collections.immutable.persistentListOf
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * The notes list's projection of its own state.
 *
 * The projection used to be one mapper shared by three screens, and it was never
 * tested: when it was inlined into the screens, the same loading/empty/error/ready
 * projection was written out three times, with nothing to say that a branch had
 * been dropped or a code changed.
 *
 * The tests here pin that projection: the empty branch is empty, the error branch
 * keeps the message and the screen's own error code, and the ready branch is the
 * list in the order the screen renders it — pinned notes first.
 */
@Tag("fast")
class NotesContentStateTest {
    @Test
    fun `a loading state is loading`() {
        val state = NotesUiState.Loading(NoteFilter.All, NoteSortOrder.UpdatedDesc, query())

        assertIs<ContentState.Loading>(state.toContentState())
    }

    @Test
    fun `an empty list is empty`() {
        val state = content(NotesListState())

        assertIs<ContentState.Empty>(state.toContentState())
    }

    @Test
    fun `an error keeps its message and the screen's own error code`() {
        val state = NotesUiState.Error("the list did not come", NoteFilter.All, NoteSortOrder.UpdatedDesc, query())

        val error = assertIs<ContentState.Error>(state.toContentState())
        assertEquals("the list did not come", error.error.message)
        assertEquals("notes.render.failed", error.error.code)
    }

    @Test
    fun `the ready list is the notes in the order the screen renders them`() {
        val pinned = NotePreviewSamples.note(id = "n1", title = "Pinned")
        val unpinned = NotePreviewSamples.note(id = "n2", title = "Unpinned")
        val state =
            content(
                NotesListState(
                    pinned = persistentListOf(pinned),
                    unpinned = persistentListOf(unpinned),
                ),
            )

        val ready =
            state.toContentState() as? ContentState.Ready<*>
                ?: fail("the ready branch carries the notes")

        assertEquals(
            listOf("Pinned", "Unpinned"),
            (ready.value as List<*>).map { (it as Note).title },
            "the pinned note comes first",
        )
    }

    private fun content(list: NotesListState): NotesUiState.Content =
        NotesUiState.Content(list, NoteFilter.All, NoteSortOrder.UpdatedDesc, query())

    private fun query(): FieldOwnedText = FieldOwnedText.empty()
}
