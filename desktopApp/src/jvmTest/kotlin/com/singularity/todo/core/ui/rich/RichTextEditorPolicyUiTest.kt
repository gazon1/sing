package com.singularity.todo.core.ui.rich

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.theme.SingularityTheme
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskDescriptionField
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickContentDescriptionScrolled
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The app's configuration of the editor, as the editor behaves.
 *
 * The policy of the app is a set of decisions about what the editor does when
 * the user types: an address becomes a link, a list marker stays text, and the
 * selection survives the focus leaving the editor for the formatting bar.
 *
 * These are the decisions that a Desktop Compose test can establish. The IME,
 * the clipboard and the keyboard are the platform's, and a Desktop test says
 * nothing about them — that gap is recorded, not closed.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class RichTextEditorPolicyUiTest {
    @Test
    fun `a typed address becomes a link`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("https://example.com ")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(html.contains("<a"), "the address became a link: $html")
            assertTrue(html.contains("https://example.com"), "the link points at the address: $html")
        }

    @Test
    fun `a typed internal address stays text`() =
        runIsolatedComposeTest {
            // The app's own links are the app's business: the editor may not turn
            // a `note://` address into a link of its own, or the app would have two
            // kinds of link to the same note and one routing to answer for.
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("note://n1 ")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(!html.contains("<a"), "the internal address stayed text: $html")
        }

    @Test
    fun `a typed task address stays text`() =
        runIsolatedComposeTest {
            // The app's own links are the app's business: the editor may not turn
            // a `task://` address into a link of its own, or the app would have
            // two kinds of link to the same task and one routing to answer for.
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("task://t1 ")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(!html.contains("<a"), "the internal address stayed text: $html")
        }

    @Test
    fun `the link is a step of its own`() =
        runIsolatedComposeTest {
            // The library makes the link its own undo step: one undo takes the
            // link away and keeps the text. A link that came back with the text
            // would make the undo of a typing a surprise.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("https://example.com ")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val before = dispatched.size
            checkNotNull(session).undo()
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.size > before }

            val html = dispatched.last()
            assertTrue(!html.contains("<a"), "the undo took the link away: $html")
            assertTrue(html.contains("https://example.com"), "the undo kept the text: $html")
        }

    @Test
    fun `an address followed by Enter becomes a link`() =
        runIsolatedComposeTest {
            // The library links an address when a space or an Enter follows it.
            // The Enter is the end of the line, and a line that ends in an
            // address is the address of a line, not a word in it.
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("https://example.com\n")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(html.contains("<a"), "the address became a link: $html")
        }

    @Test
    fun `a typed list marker stays text`() =
        runIsolatedComposeTest {
            // The typing shortcuts are off: a note that says `- item` says it, and
            // it does not become a list behind the user's back.
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("- item")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(!html.contains("<ul"), "the marker stayed text: $html")
            assertTrue(!html.contains("<li"), "the marker stayed text: $html")
        }

    @Test
    fun `a typed heading marker stays text`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p></p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput("# Title")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(!html.contains("<h1"), "the marker stayed text: $html")
        }

    @Test
    fun `the selection survives the toolbar taking the focus`() =
        runIsolatedComposeTest {
            // The formatting bar is a row of buttons, and a button that takes the
            // focus makes the text field collapse the selection. A toolbar that
            // cannot see the selection formats nothing — so the editor keeps the
            // range while it is unfocused, and the button formats the text the
            // user had selected.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
                EditorToolbar(created)
            }
            waitForIdle()

            checkNotNull(session).select(TextRange(0, 5))
            waitForIdle()

            clickContentDescriptionScrolled("Bold")

            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(html.contains("<b") || html.contains("<strong"), "the selected text was formatted: $html")
            assertEquals("Hello", visibleText(html), "the formatting left the text alone: $html")
        }

    @Test
    fun `the selection survives the toolbar taking the focus in the description field`() =
        runIsolatedComposeTest {
            // The task description is the other editable surface: it is drawn as
            // a field without a container, and it has a formatting bar of its
            // own. A selection that survived the bar in the note editor and not
            // in the description would be a selection that depends on the
            // surface rather than on the policy — and the description is where
            // the user writes the most text.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "t1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditorField(created, modifier = Modifier.testTag(EDITOR_TAG))
                EditorToolbar(created)
            }
            waitForIdle()

            checkNotNull(session).select(TextRange(0, 5))
            waitForIdle()

            clickContentDescriptionScrolled("Bold")

            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(html.contains("<b") || html.contains("<strong"), "the selected text was formatted: $html")
            assertEquals("Hello", visibleText(html), "the formatting left the text alone: $html")
        }

    @Test
    fun `the selection survives the toolbar in the task description field itself`() =
        runIsolatedComposeTest {
            // The description of a task is the other editable surface, and it is
            // a screen of its own: it draws its own field and its own bar, and
            // the policy has to hold there too. A selection that survives the
            // bar in the note editor and not in the task's own description would
            // be a selection that depends on the surface rather than on the
            // policy — and the description is where the person writes the most
            // text.
            val dispatched = mutableListOf<String>()

            setContent {
                SingularityTheme {
                    TaskDescriptionField(
                        taskId = "t1",
                        source = StaticText("<p>Hello</p>"),
                        onDescriptionChange = { html -> dispatched += html },
                        alwaysEditable = true,
                    )
                }
            }
            waitForIdle()

            awaitTag(TestTags.TASK_EDITOR_DESCRIPTION_INPUT).performTextInputSelection(TextRange(0, 5))
            waitForIdle()

            clickContentDescriptionScrolled("Bold")

            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(html.contains("<b") || html.contains("<strong"), "the selected text was formatted: $html")
            assertEquals("Hello", visibleText(html), "the formatting left the text alone: $html")
        }

    @Test
    fun `both editable adapters preserve literal shortcuts and link only web addresses`() =
        runIsolatedComposeTest {
            var editor: EditorSession? = null
            var field: EditorSession? = null
            setContent {
                val full = rememberRichTextSession("editor", "") {}
                val bare = rememberRichTextSession("field", "") {}
                SideEffect {
                    editor = full
                    field = bare
                }
                Column {
                    RichTextEditor(full, modifier = Modifier.testTag("full"))
                    RichTextEditorField(bare, modifier = Modifier.testTag("bare"))
                }
            }
            val input =
                listOf(
                    "#",
                    " ",
                    "Title\n",
                    "-",
                    " ",
                    "item\n",
                    "**",
                    "bold",
                    "**",
                    " 2 * 3 = 6 ",
                    "https://example.com",
                    " ",
                    "note://n1",
                    " ",
                )
            for (tag in listOf("full", "bare")) {
                val node = awaitTag(tag)
                for (part in input) {
                    node.performTextInput(part)
                    waitForIdle()
                }
            }
            val full = checkNotNull(editor)
            val bare = checkNotNull(field)
            assertEquals(full.html, bare.html)
            assertEquals(full.text, bare.text)
            assertTrue(full.text.contains("**bold** 2 * 3 = 6"))
            assertTrue(full.text.contains("# Title"))
            assertTrue(full.text.contains("- item"))
            assertTrue(full.html.contains("href=\"https://example.com\""))
            assertTrue(!full.html.contains("href=\"note://"))
            assertTrue(!full.html.contains("<h1"))
            assertTrue(!full.html.contains("<li"))
        }

    private companion object {
        /** The editor's tag, so that a test can type into it. */
        const val EDITOR_TAG = "rich_editor_policy"

        /** How long a test waits for the owner to hear about a change. */
        const val TIMEOUT_MS = 5_000L
    }
}

/**
 * The text the reader sees: the document without its tags.
 */
private fun visibleText(html: String): String = html.replace(Regex("<[^>]*>"), "")
