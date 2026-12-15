package com.singularity.todo.feature.notes

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.rich.rememberRichTextSession
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorScreenContent
import com.singularity.todo.test.helpers.awaitContentDescriptionDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The note editor's input while the editor is on its way out.
 *
 * The closing write settles before the navigation is delivered, so the editor is
 * still on screen in the window between the two — and the writer is sealed from
 * that moment on. An editing surface that stayed open in that window would change
 * what the editor shows without changing what the store holds: the user pressed
 * Bold, the text on screen got bold, and the note kept the text as it was.
 *
 * The title field and the rich editor close with the rest of the input. The
 * formatting bar closes with them, and that is the half that is easy to miss: the
 * bar does not type into the editor, it applies the action to the rich text state
 * behind the editor's back, so a read-only editor does not stop it.
 *
 * @see NoteEditorClosingWriteTest — the writer side of the same window.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class NoteEditorClosingInputTest {
    @Test
    fun the_formatting_bar_cannot_change_the_content_while_the_editor_closes() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null
            setContent {
                Editor(
                    readOnly = true,
                    onBodyChange = { dispatched += it },
                    onSession = { session = it },
                )
            }

            waitForIdle()

            awaitContentDescriptionDisplayed("Bold").assertIsNotEnabled()

            val before = checkNotNull(session).html

            // The bar applies the action to the rich text state and dispatches the
            // result. A disabled bar does neither: the content the editor shows is
            // the content the store holds.
            selectTheFirstWord(session)
            awaitContentDescriptionDisplayed("Bold").performClick()
            waitForIdle()

            assertTrue(dispatched.isEmpty(), "a closed editor must not dispatch a body change")
            assertEquals(
                before,
                checkNotNull(session).html,
                "a closed editor must not change the content it shows",
            )
        }

    @Test
    fun the_formatting_bar_still_formats_while_the_editor_is_open() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null
            setContent {
                Editor(
                    readOnly = false,
                    onBodyChange = { dispatched += it },
                    onSession = { session = it },
                )
            }

            waitForIdle()

            awaitContentDescriptionDisplayed("Bold").assertIsEnabled()

            selectTheFirstWord(session)
            awaitContentDescriptionDisplayed("Bold").performClick()
            waitForIdle()

            assertTrue(dispatched.isNotEmpty(), "an open editor must be able to format its content")
            val html = checkNotNull(session).html
            assertTrue(
                visibleText(html) == "Discuss the roadmap",
                "an open editor must keep the text it shows: $html",
            )
            assertTrue(
                html != "<p>Discuss the roadmap</p>",
                "an open editor must change the content it shows: $html",
            )
        }
}

/**
 * The text the reader sees: the document without its tags.
 *
 * The formatting splits the text into tags, so a check for the text itself has to
 * look past them — the words are what the reader has, the tags are how they are
 * marked.
 */
private fun visibleText(html: String): String = html.replace(Regex("<[^>]*>"), "")

/**
 * Selects the first word of the body.
 *
 * A formatting action applies to the selection, and a collapsed caret carries no
 * text to format — the click would change the typing style, not the content, and
 * the content is what this test is about.
 */
@OptIn(ExperimentalTestApi::class)
private fun DesktopComposeUiTest.selectTheFirstWord(session: EditorSession?) {
    checkNotNull(session).select(TextRange(0, 6))
    waitForIdle()
}

/** The note editor's content, with the closing state the test asks for. */
@androidx.compose.runtime.Composable
private fun Editor(
    readOnly: Boolean,
    onBodyChange: (String) -> Unit,
    onSession: (EditorSession) -> Unit,
) {
    val draft =
        EditorState.Editing(
            id = "n1",
            title = Revisioned.initial("Roadmap"),
            html = Revisioned.initial("<p>Discuss the roadmap</p>"),
        )
    SingularityTheme {
        NotesPreviewWrapper {
            val editorSession =
                rememberRichTextSession(key = draft.id, initialHtml = draft.bodySource.text) { html ->
                    onBodyChange(html)
                }
            SideEffect { onSession(editorSession) }
            NoteEditorScreenContent(
                editorState = DraftUiState(draft = draft),
                session = editorSession,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = {},
                onSaveNow = {},
                onBack = {},
                readOnly = readOnly,
            )
        }
    }
}
