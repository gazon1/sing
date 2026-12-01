package com.singularity.todo.feature.flows.notes

import androidx.compose.ui.test.ExperimentalTestApi
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runDesktopAppTest
import com.singularity.todo.test.helpers.submitTag
import com.singularity.todo.test.helpers.tapTab
import com.singularity.todo.test.helpers.typeIntoTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Leaving the note editor writes what was typed.
 *
 * The editor autosaves, but the debounce is real time: a keystroke that arrived
 * inside it was not in the repository yet when the back button was pressed. Closing
 * used to discard the draft, and the pending autosave then wrote the *old* body over
 * the new one — the note came back without the text (#2724). Closing is a write now,
 * and these two flows are the two directions of it: a body the repository does not
 * hold yet is written by the close, and a body it already holds stays where it is.
 *
 * The dirty case depends on the debounce being real time here — the repository write
 * has not happened yet when the back button is pressed, which is exactly the window
 * the bug lived in. The clean case reaches a stored draft through the editor's own
 * save rather than by waiting out the debounce: the "Saved" pill appears after the
 * write completed, so waiting for it is waiting for the draft to be clean.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class NoteEditorBackPersistsFlowTest {
    @Test
    fun back_with_unstored_text_writes_the_body() =
        runDesktopAppTest(checkA11y = true) { koin ->
            tapTab("Notes")

            // The quick-add creates the note and opens the editor for it; the body typed
            // here is what the autosave has not written yet.
            typeIntoTag(TestTags.NOTES_QUICK_ADD_INPUT, "Groceries")
            submitTag(TestTags.NOTES_QUICK_ADD_INPUT)
            assertTagDisplayed(TestTags.NOTE_EDITOR_BODY)
            typeIntoTag(TestTags.NOTE_EDITOR_BODY, "Discuss roadmap")

            clickTag(TestTags.NOTE_EDITOR_BACK)

            // Nothing is asked: the back gesture writes, it does not discard.
            assertTagNotExists(TestTags.Dialog.title("Discard changes?"))
            awaitTagGone(TestTags.NOTE_EDITOR_BODY)

            // And the note holds the body that was on screen a moment ago.
            val repository = koin.get<NotesRepository>()
            // The closing write happens *before* the editor is left, on the editor's own
            // scope — the screen pops only once that write succeeded. The debounce in
            // front of it is real time, and the wait therefore runs on a real dispatcher.
            var lastSeen: String? = null
            val body =
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(10.seconds) {
                        repository
                            .watchRootNotes()
                            .map { notes ->
                                notes.firstOrNull { it.title == "Groceries" }?.bodyHtml.also { html ->
                                    lastSeen = html
                                }
                            }.firstOrNull { it?.contains("Discuss roadmap") == true }
                    }
                }
            assertTrue(
                body != null,
                "the body did not reach the note; the note's body was: $lastSeen",
            )
        }

    /**
     * The title is a field of its own, and it reaches the draft asynchronously.
     *
     * The body is dispatched by the editor's session, the title by the text field's
     * bridge — and both land a beat after the keystroke. The close writes the draft,
     * so the title has to be pushed before the write, or the note keeps the title from
     * before the last keystroke (#2724).
     *
     * The note is named by its identity, not by its title: the title is what the edit
     * changes, so a title is what a test cannot hold on to. The quick-add created the
     * note before the edit, so its id is captured while the old title is still on it,
     * and the assertion below is about that note.
     */
    @Test
    fun back_writes_the_title_that_was_on_screen() =
        runDesktopAppTest(checkA11y = true) { koin ->
            tapTab("Notes")
            typeIntoTag(TestTags.NOTES_QUICK_ADD_INPUT, "Groceries")
            submitTag(TestTags.NOTES_QUICK_ADD_INPUT)
            assertTagDisplayed(TestTags.NOTE_EDITOR_BODY)

            val repository = koin.get<NotesRepository>()
            // The quick-add created the note, so it is in the repository with its first
            // title — that is when its identity can be read.
            val noteId =
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(10.seconds) {
                        repository
                            .watchRootNotes()
                            .map { notes -> notes.firstOrNull { it.title == "Groceries" }?.id?.value }
                            .firstOrNull { it != null }
                    }
                }
            assertTrue(noteId != null, "the quick-add did not create the note the title edit writes to")

            typeIntoTag(TestTags.NOTE_EDITOR_TITLE_INPUT, "Groceries and chores")
            clickTag(TestTags.NOTE_EDITOR_BACK)

            assertTagNotExists(TestTags.Dialog.title("Discard changes?"))
            awaitTagGone(TestTags.NOTE_EDITOR_BODY)

            var lastSeen: List<String> = emptyList()
            val notes =
                withContext(Dispatchers.Default) {
                    withTimeoutOrNull(10.seconds) {
                        repository
                            .watchRootNotes()
                            .map { list ->
                                list.filter { it.title == "Groceries and chores" }.map { it.id.value }.also { ids ->
                                    lastSeen = ids
                                }
                            }.firstOrNull { list ->
                                list.any { it == noteId }
                            }
                    }
                }
            assertEquals(
                listOf(noteId),
                notes,
                "the title did not reach the note; the notes carrying it were: $lastSeen",
            )
        }

    @Test
    fun back_with_a_stored_draft_leaves_without_asking() =
        runDesktopAppTest(checkA11y = true) {
            tapTab("Notes")
            typeIntoTag(TestTags.NOTES_QUICK_ADD_INPUT, "Groceries")
            submitTag(TestTags.NOTES_QUICK_ADD_INPUT)
            assertTagDisplayed(TestTags.NOTE_EDITOR_BODY)

            typeIntoTag(TestTags.NOTE_EDITOR_BODY, "Discuss roadmap")
            clickTag(TestTags.NOTE_EDITOR_SAVE)

            // The pill is shown *after* the write, so waiting for it is waiting for the
            // draft to be clean. Without it the back press below races the save.
            awaitTag(TestTags.NOTE_EDITOR_SAVED_INDICATOR)

            clickTag(TestTags.NOTE_EDITOR_BACK)

            assertTagNotExists(TestTags.Dialog.title("Discard changes?"))
            awaitTagGone(TestTags.NOTE_EDITOR_BODY)
        }
}
