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
            // The closing write runs on the application's persistence scope — a scope
            // that outlives the screen — and the debounce in front of it is real time:
            // a suspending timeout on the test's virtual clock fires long before the
            // write could happen. The wait therefore runs on a real dispatcher.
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
