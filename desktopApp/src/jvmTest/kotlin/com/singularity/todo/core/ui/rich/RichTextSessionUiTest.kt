package com.singularity.todo.core.ui.rich

import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The session, as Compose sees it.
 *
 * The session's own rules — what is dispatched, what is a baseline — are tested
 * without a runtime (`EditorSessionTest`). What cannot be tested without one is
 * the session's **life**: it is remembered, it is keyed to a document, and it
 * watches that document. Three things go wrong in ways only a composition shows:
 *
 * - the load dispatches itself, and every open of a note writes it back;
 * - switching documents keeps the old document's state and history;
 * - a caller that hands over a new lambda on every recomposition gets a new
 *   session each time, and loses the selection and the history with it.
 *
 * And one thing is only true with a runtime: a keystroke. The editor widget
 * changes the document behind the session's back, and the session has to hear
 * about it and hand the owner the document's HTML. That is what the owner of a
 * document gets, and it is what the tests below look at — the HTML the owner's
 * callback was given, and nothing about how the session came to know.
 *
 * ## Waiting
 *
 * The observation runs on the frame clock, so a change that was made while the
 * clock was stopped is delivered when the clock moves again. The tests that need
 * that race stop the clock, make the change, and then let the clock run — the
 * frame clock is the only thing that has to be waited for, and
 * `waitUntil` does it: it advances the frames a stopped clock owes.
 *
 * No test sleeps, and no test counts the frames something else might have
 * produced.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("slow")
@Tag("slow:compose")
class RichTextSessionUiTest {
    @Test
    fun `the loaded content is not an edit`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
            }

            waitForIdle()

            assertTrue(dispatched.isEmpty(), "the load is not an edit: $dispatched")
            assertEquals("Hello", visibleText(checkNotNull(session).html), "the session shows what it was given")
        }

    @Test
    fun `a typed text reaches the owner`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput(" typed")

            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            assertTrue(
                dispatched.last().contains("typed"),
                "the owner has the text the user typed: $dispatched",
            )
            assertEquals(
                dispatched.size,
                dispatched.distinct().size,
                "the same content was sent twice: $dispatched",
            )
        }

    @Test
    fun `a document that did not change is not sent again`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var tick by mutableStateOf(0)

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
                // The tick is read, so that changing it composes the content
                // again — a composition that changes nothing must not produce
                // another change for the owner.
                Text(text = "$tick")
            }
            waitForIdle()

            awaitTag(EDITOR_TAG).performTextInput(" typed")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }
            val afterTheEdit = dispatched.size

            tick = 1
            waitForIdle()

            assertEquals(afterTheEdit, dispatched.size, "an unchanged document is not sent again: $dispatched")
        }

    @Test
    fun `another document gets a fresh state and a fresh history`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var key by mutableStateOf("n1")
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = key, initialHtml = "<p>$key</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
            }
            waitForIdle()

            // An edit on the first document, so that it has a history of its own.
            checkNotNull(session).insertLink(url = "https://example.com", text = "example.com")
            waitForIdle()
            assertTrue(checkNotNull(session).canUndo, "the edit is something to undo")

            key = "n2"
            waitForIdle()

            val second = checkNotNull(session)
            assertEquals("n2", visibleText(second.html), "the new document shows the new content")
            assertFalse(second.canUndo, "the new document has no history of its own")
        }

    @Test
    fun `a new callback does not make a new session`() =
        runIsolatedComposeTest {
            val first = mutableListOf<String>()
            val second = mutableListOf<String>()
            var callback by mutableStateOf<(String) -> Unit>({ html -> first += html })
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>", onHtmlChange = callback)
                SideEffect { session = created }
            }
            waitForIdle()

            val before = checkNotNull(session)

            // An edit and a selection, made before the callback is replaced: a
            // session that is rebuilt when the callback changes would lose both,
            // and an object identity check would not notice.
            before.select(TextRange(0, 5))
            before.apply(EditorAction.Bold)
            waitForIdle()
            assertTrue(before.canUndo, "the edit is something to undo")
            // The selection, established right before the callback is replaced:
            // the link below goes onto the selected text, and only if the
            // selection is still there after the replacement.
            before.select(TextRange(0, 5))
            val htmlBefore = before.html
            val dispatchedBefore = first.size

            callback = { html -> second += html }
            waitForIdle()

            assertSame(before, checkNotNull(session), "a new lambda is not a new document")
            assertTrue(checkNotNull(session).canUndo, "the history survived the new callback")
            assertEquals(htmlBefore, checkNotNull(session).html, "the document survived the new callback")
            assertEquals(dispatchedBefore, first.size, "the old callback heard nothing on the replacement")

            // The selection survived too: the link goes onto the selected text
            // instead of being written at the caret.
            before.insertLink(url = "https://example.com", text = "example.com")
            waitForIdle()

            assertTrue(second.isNotEmpty(), "the session talks to the callback it was given last")
            assertTrue(
                second.last().contains("<a") &&
                    second.last().contains("Hello") &&
                    !second.last().contains(">example.com<"),
                "the link went onto the selected text: ${second.last()}",
            )
            assertEquals(dispatchedBefore, first.size, "the old callback heard nothing more")
        }

    @Test
    fun `a flush dispatches the content once`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
            }
            waitForIdle()

            checkNotNull(session).insertLink(url = "https://example.com", text = "example.com")
            waitForIdle()
            val afterTheEdit = dispatched.size

            checkNotNull(session).flush()
            waitForIdle()

            assertEquals(afterTheEdit, dispatched.size, "a flush does not dispatch twice: $dispatched")
        }

    @Test
    fun `an edit made before the first observation is not lost`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            // The clock is stopped before anything is put on the screen: the
            // observation has not started, and the edit is made before it does. A
            // guard that dropped the first emission would drop the edit with it.
            mainClock.autoAdvance = false

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }

            awaitTag(EDITOR_TAG).performTextInput("typed")

            assertTrue(
                dispatched.isEmpty(),
                "the observation ran before the edit: $dispatched",
            )

            // The clock moves: the observation sees the document for the first
            // time, and the edit is in it.
            mainClock.autoAdvance = true
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            assertTrue(
                dispatched.last().contains("typed"),
                "the edit that came before the first observation was lost: $dispatched",
            )
            assertTrue(
                checkNotNull(session).html.contains("typed"),
                "the edit reached the document: " + checkNotNull(session).html,
            )
        }

    @Test
    fun `a flush in the same frame as the last keystroke writes what the user sees`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            // The clock is stopped before anything is put on the screen, so the
            // observation cannot have run: what the owner gets is what the flush
            // gives it, and nothing else.
            mainClock.autoAdvance = false

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }

            awaitTag(EDITOR_TAG).performTextInput("typed")

            assertTrue(
                dispatched.isEmpty(),
                "the observation ran before the flush: $dispatched",
            )

            // The same frame: the observation has not run yet, so a save that
            // waits for it would write the text from before the last keystroke.
            checkNotNull(session).flush()

            assertTrue(dispatched.isNotEmpty(), "the flush did not reach the owner: $dispatched")
            assertTrue(
                dispatched.last().contains("typed"),
                "the flush carries the text the user sees: $dispatched",
            )

            // The content the flush sent — this is what the owner has now.
            val flushed = dispatched.last()

            // Now the observation runs. It must not send what the flush has
            // already sent: the document has not changed since the flush, so the
            // observation has nothing new to say.
            //
            // The next keystroke is what proves that the observation had its turn:
            // the owner hears about it, and it is a different content.
            awaitTag(EDITOR_TAG).performTextInput(" more")
            mainClock.autoAdvance = true
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.size > 1 }

            assertEquals(
                1,
                dispatched.count { it == flushed },
                "the observation sent what the flush had already sent: $dispatched",
            )
            assertTrue(
                dispatched.last().contains("more"),
                "the owner has the newest text: $dispatched",
            )
        }

    @Test
    fun `a formatting change reaches the owner`() =
        runIsolatedComposeTest {
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
            }
            waitForIdle()

            // A formatting change leaves the text alone: the save that follows it
            // has to carry the formatting, not the text from before it.
            checkNotNull(session).select(TextRange(0, 5))
            checkNotNull(session).apply(EditorAction.Bold)

            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            val html = dispatched.last()
            assertTrue(
                html.contains("<b") || html.contains("<strong"),
                "the formatting reached the owner: $html",
            )
            assertEquals("Hello", visibleText(html), "the formatting left the text alone: $html")
        }

    @Test
    fun `an undo and a redo change the document and reach the owner`() =
        runIsolatedComposeTest {
            // The undo buttons are the toolbar's, and the toolbar reads their state
            // from the session. What matters for the owner is that the history is
            // not the library's private business: a document the user undid is a
            // document the owner has to hear about, or the saved document is the
            // one the user took back.
            val dispatched = mutableListOf<String>()
            var session: EditorSession? = null

            setContent {
                val created =
                    rememberRichTextSession(key = "n1", initialHtml = "<p>Hello</p>") { html ->
                        dispatched += html
                    }
                SideEffect { session = created }
                RichTextEditor(created, modifier = Modifier.testTag(EDITOR_TAG))
            }
            waitForIdle()

            val beforeTheEdit = checkNotNull(session).html
            awaitTag(EDITOR_TAG).performTextInput("typed")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }
            val afterTheEdit = checkNotNull(session).html
            assertTrue(dispatched.last().contains("typed"), "the owner has the edit: $dispatched")

            assertTrue(checkNotNull(session).canUndo, "the edit is something to undo")
            assertFalse(checkNotNull(session).canRedo, "an edit clears the way back")

            checkNotNull(session).undo()
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.lastOrNull()?.contains("typed") == false }

            assertEquals(beforeTheEdit, checkNotNull(session).html, "the undo took the document back")
            assertFalse(checkNotNull(session).canUndo, "there is nothing before the edit")
            assertTrue(checkNotNull(session).canRedo, "what was undone can be done again")

            checkNotNull(session).redo()
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.lastOrNull()?.contains("typed") == true }

            assertEquals(afterTheEdit, checkNotNull(session).html, "the redo brought the edit back")
            assertTrue(checkNotNull(session).canUndo, "the redone edit is something to undo again")
            assertFalse(checkNotNull(session).canRedo, "there is nothing after the redo")
        }

    private companion object {
        /** The editor's tag, so that a test can type into it. */
        const val EDITOR_TAG = "rich_editor"

        /** How long a test waits for the owner to hear about a change. */
        const val TIMEOUT_MS = 5_000L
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
