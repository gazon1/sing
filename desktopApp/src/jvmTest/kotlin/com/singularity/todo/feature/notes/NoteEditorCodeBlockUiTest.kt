@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.notes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.rich.rememberRichTextSession
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.screen.NoteEditorScreenContent
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.clickText
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A code block goes into the note as a block of code.
 *
 * The block is a new kind of thing in a note, and the path it takes is the
 * production one: the real toolbar, the real overflow menu, the real dialog,
 * the real session. A block that reached the document only through the
 * adapter's own API would be a block the person could not have written.
 *
 * The block is written into the document as a `<pre>` with the language in the
 * class of the code inside it — the shape the library reads and writes, so the
 * block is stored, synced and projected to Markdown like any other content.
 */
@Tag("slow")
@Tag("slow:compose")
class NoteEditorCodeBlockUiTest {
    @Test
    fun `a code block goes into the note as a block of code`() =
        runIsolatedComposeTest {
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            // The action is in the overflow menu, next to the other families.
            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            waitForIdle()

            // The language of the block is asked of the person who wants it.
            clickText("kotlin")
            waitForIdle()

            val html = checkNotNull(session).html
            assertTrue(html.contains("<pre"), "the note has a code block: $html")
            assertTrue(html.contains("language-kotlin"), "the block knows its language: $html")
        }

    @Test
    fun `the code that is typed into the block stays in the block`() =
        runIsolatedComposeTest {
            // The block is asked for empty and the code is typed into it: the
            // caret has to be inside the block for that, and the text that is
            // typed has to stay in the block and not fall into the note.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({ html -> dispatched += html }) { created -> session = created }
            }
            waitForIdle()

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            waitForIdle()
            clickText("kotlin")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInput("val x = 1")
            waitForIdle()

            val html = checkNotNull(session).html
            val block = Regex("<pre>.*?</pre>", RegexOption.DOT_MATCHES_ALL).find(html)?.value.orEmpty()
            assertTrue(block.contains("val x = 1"), "the code is in the block: $html")
            assertTrue(block.contains("language-kotlin"), "the block knows its language: $html")
            assertTrue(
                html.contains("The roadmap and the roadmap again"),
                "the text of the note is still there: $html",
            )
        }

    @Test
    fun `the undo takes the block away and the redo puts it back`() =
        runIsolatedComposeTest {
            // The block is one step of the history: one undo takes it away and
            // one redo puts it back. A block that could not be taken back would
            // be a block a person could not undo by accident.
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            waitForIdle()
            clickText("kotlin")
            waitForIdle()

            assertTrue(checkNotNull(session).html.contains("<pre"), "the note has a code block")

            clickContentDescriptionScrolled("Undo")
            waitForIdle()

            assertFalse(
                checkNotNull(session).html.contains("<pre"),
                "the undo took the block away: ${checkNotNull(session).html}",
            )

            clickContentDescriptionScrolled("Redo")
            waitForIdle()

            assertTrue(
                checkNotNull(session).html.contains("<pre"),
                "the redo put the block back: ${checkNotNull(session).html}",
            )
        }

    @Test
    fun `the code typed into the block keeps its lines`() =
        runIsolatedComposeTest {
            // A block of code is several lines, and the person types it as
            // several lines: the lines stay lines of the block, and the owner
            // is given the block with them in it.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({ html -> dispatched += html }) { created -> session = created }
            }
            waitForIdle()

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            waitForIdle()
            clickText("kotlin")
            waitForIdle()

            awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInput("val x = 1\nval y = 2")
            waitForIdle()

            val html = checkNotNull(session).html
            val block = Regex("<pre>.*?</pre>", RegexOption.DOT_MATCHES_ALL).find(html)?.value.orEmpty()
            assertTrue(block.contains("val x = 1"), "the first line is in the block: $html")
            assertTrue(block.contains("val y = 2"), "the second line is in the block: $html")
            assertTrue(
                dispatched.lastOrNull()?.contains("<pre") == true,
                "the owner was given the block: ${dispatched.lastOrNull()}",
            )
        }

    @Test
    fun `the text typed after the block stays after the block`() =
        runIsolatedComposeTest {
            // The block is a part of the note, not the end of it: the person
            // carries on writing below it, and what they write there is text of
            // the note — not code of the block.
            var session: EditorSession? = null

            setContent {
                NoteEditorUnderTest({}) { created -> session = created }
            }
            waitForIdle()

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            waitForIdle()
            clickText("kotlin")
            waitForIdle()

            // The caret goes to the end of the note — the paragraph that
            // follows the block — and the person types there.
            val text = checkNotNull(session).text
            assertTrue(text.contains("The roadmap"), "the note still has its text: $text")
            val end = text.length
            awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInputSelection(TextRange(end, end))
            awaitTag(TestTags.NOTE_EDITOR_BODY).performTextInput(" and after")
            waitForIdle()

            val html = checkNotNull(session).html
            val block = Regex("<pre>.*?</pre>", RegexOption.DOT_MATCHES_ALL).find(html)?.value.orEmpty()
            assertTrue(!block.contains("and after"), "the text did not fall into the block: $html")
            val afterBlock = html.substringAfter("</pre>", missingDelimiterValue = "")
            assertTrue(afterBlock.contains("and after"), "the text is after the block: $html")
        }

    @Test
    fun `a second block after a typed block has its own language`() =
        runIsolatedComposeTest {
            var created: EditorSession? = null
            setContent { NoteEditorUnderTest({}) { created = it } }
            waitForIdle()
            val session = checkNotNull(created)
            runOnIdle { session.replaceContent("<p><b>roadmap</b></p>") }
            waitForIdle()
            val body = awaitTag(TestTags.NOTE_EDITOR_BODY)
            body.performTextInputSelection(TextRange(session.text.length))
            waitForIdle()

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            clickText("kotlin")
            body.performTextInput("roadmapOne")
            waitForIdle()

            assertTrue(
                session.html.contains("<pre><code class=\"language-kotlin\">roadmapOne</code></pre>"),
                session.html,
            )

            // The first block's caret is still inside its last line. A successive
            // block action must start a distinct block after it.

            clickContentDescriptionScrolled("More formatting options")
            clickText("Code block")
            clickText("java")
            waitForIdle()
            body.performTextInput("roadmapTwo")
            waitForIdle()

            assertTrue(
                session.html.contains("<pre><code class=\"language-kotlin\">roadmapOne</code></pre>"),
                session.html,
            )
            assertTrue(
                session.html.contains("<pre><code class=\"language-java\">roadmapTwo</code></pre>"),
                session.html,
            )
        }
}

/**
 * The note editor's content, without its ViewModel.
 *
 * The screen is the real one — the real toolbar, the real top bar, the real
 * dialog — and the document behind it is a session over a note that is already
 * written, so the editor opens on content and not on an empty field.
 *
 * @param onDispatch the HTML the owner is given, one call per change.
 * @param onSession the session the screen draws, so that a test can ask the
 *   document what it holds.
 */
@Composable
internal fun NoteEditorUnderTest(
    onDispatch: (String) -> Unit,
    onSession: (EditorSession) -> Unit,
) {
    val draft =
        EditorState.Editing(
            id = "n1",
            title = Revisioned.initial("Roadmap"),
            html = Revisioned.initial("<p>The roadmap and the roadmap again</p>"),
        )
    SingularityTheme {
        NotesPreviewWrapper {
            val session =
                rememberRichTextSession(key = draft.id, initialHtml = draft.bodySource.text) { html ->
                    onDispatch(html)
                }
            SideEffect { onSession(session) }
            NoteEditorScreenContent(
                editorState = DraftUiState(draft = draft),
                session = session,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = {},
                onSaveNow = {},
                onBack = {},
            )
        }
    }
}
