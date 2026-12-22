package com.singularity.todo.feature.flows.notes

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.clickText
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
import kotlin.test.assertNotNull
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

    @Test
    fun code_blocks_and_search_survive_saving_and_reopening() =
        runDesktopAppTest { koin ->
            val repository = koin.get<NotesRepository>()
            tapTab("Notes")
            typeIntoTag(TestTags.NOTES_QUICK_ADD_INPUT, "Code examples")
            submitTag(TestTags.NOTES_QUICK_ADD_INPUT)

            val body = awaitTag(TestTags.NOTE_EDITOR_BODY)
            body.performTextInput("roadmap tail")
            body.performTextInputSelection(TextRange(0, 7))
            waitForIdle()
            clickContentDescriptionScrolled("Bold")
            body.performTextInputSelection(TextRange(0))
            waitForIdle()

            insertCodeBlock("kotlin", "roadmapOne")

            val afterFirst = body.fetchSemanticsNode().config[SemanticsProperties.InputText].text
            body.performTextInputSelection(TextRange(afterFirst.indexOf("tail")))
            waitForIdle()
            insertCodeBlock("java", "roadmapTwo")

            // Include the following paragraph separator to delete the block itself.
            // Recreate the code at the same position with a different language.
            val withBoth = body.fetchSemanticsNode().config[SemanticsProperties.InputText].text
            val secondStart = withBoth.indexOf("roadmapTwo")
            assertTrue(secondStart >= 0)
            body.performTextInputSelection(TextRange(secondStart, secondStart + "roadmapTwo".length + 1))
            waitForIdle()
            body.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            val afterDeletion = body.fetchSemanticsNode().config[SemanticsProperties.InputText].text
            assertTrue("roadmapTwo" !in afterDeletion)
            body.performTextInputSelection(TextRange(afterDeletion.indexOf("tail")))
            waitForIdle()
            insertCodeBlock("python", "roadmapTwo")

            clickTag(TestTags.NOTE_EDITOR_SAVE)
            awaitTag(TestTags.NOTE_EDITOR_SAVED_INDICATOR)
            clickTag(TestTags.NOTE_EDITOR_BACK)
            awaitTagGone(TestTags.NOTE_EDITOR_BODY)

            val stored = repository.awaitBodyContaining("Code examples", "roadmapTwo")
            assertEquals(
                listOf("kotlin" to "roadmapOne", "python" to "roadmapTwo"),
                codeBlocks(stored),
            )
            assertTrue(stored.contains("<b>roadmap</b>"))
            assertTrue(stored.contains("tail"))

            clickTag(TestTags.noteItemByTitle("Code examples"))
            clickTag(TestTags.noteAction("edit"))
            clickTag(TestTags.NOTE_EDITOR_FIND)
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("roadmap")
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 3")
            clickTag(TestTags.NOTE_EDITOR_FIND_NEXT)
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("2 of 3")
            clickTag(TestTags.NOTE_EDITOR_FIND_PREVIOUS)
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 3")

            val reopened = awaitTag(TestTags.NOTE_EDITOR_BODY)
            val text = reopened.fetchSemanticsNode().config[SemanticsProperties.InputText].text
            val start = text.indexOf("roadmapTwo")
            reopened.performTextInputSelection(TextRange(start, start + "roadmap".length))
            waitForIdle()
            reopened.performTextInput("updated")
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 2")

            clickTag(TestTags.NOTE_EDITOR_BACK)
            awaitTagGone(TestTags.NOTE_EDITOR_BODY)
            val edited = repository.awaitBodyContaining("Code examples", "updatedTwo")
            assertEquals(
                listOf("kotlin" to "roadmapOne", "python" to "updatedTwo"),
                codeBlocks(edited),
            )
            assertTrue(edited.contains("<b>roadmap</b>"))
            assertTrue(edited.contains("tail"))
            assertTrue(!edited.contains("background-color"))

            clickTag(TestTags.noteAction("edit"))
            clickTag(TestTags.NOTE_EDITOR_FIND)
            awaitTag(TestTags.NOTE_EDITOR_FIND_FIELD).performTextInput("updatedTwo")
            awaitTag(TestTags.NOTE_EDITOR_FIND_COUNT).assertTextContains("1 of 1")
        }

    private fun DesktopComposeUiTest.insertCodeBlock(
        language: String,
        code: String,
    ) {
        clickContentDescriptionScrolled("More formatting options")
        clickText("Code block")
        clickText(language)
        waitForIdle()
        awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInput(code)
        waitForIdle()
    }

    private suspend fun NotesRepository.awaitBodyContaining(
        title: String,
        expected: String,
    ): String =
        assertNotNull(
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(10.seconds) {
                    watchRootNotes()
                        .map { notes -> notes.firstOrNull { it.title == title }?.bodyHtml }
                        .firstOrNull { it?.contains(expected) == true }
                }
            },
            "The note $title did not save the expected content $expected",
        )

    private fun codeBlocks(html: String): List<Pair<String, String>> =
        Regex("""<pre><code class="language-([^"]+)">(.*?)</code></pre>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()
}
