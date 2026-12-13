package com.singularity.todo.core.ui.rich

import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DesktopComposeUiTest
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
 * clock was stopped is delivered when the clock moves again. The tests wait for
 * the *result* they are about — the owner having been called — and move the clock
 * frame by frame to get there. No test sleeps, and no test counts frames that
 * something else might have produced.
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
            assertEquals("<p>Hello</p>", checkNotNull(session).html)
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

            assertEquals(1, dispatched.size, "the change arrives once: $dispatched")
            assertTrue(
                dispatched.single().contains("typed"),
                "the owner has the text the user typed: $dispatched",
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
            assertEquals("<p>n2</p>", second.html, "the new document shows the new content")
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
            assertEquals(dispatchedBefore, first.size, "the new callback did not fire on its own")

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

            // The clock is stopped: the observation has not run yet, and the edit
            // is made before it does. A guard that dropped the first emission
            // would drop the edit with it.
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

            awaitFrames { dispatched.isNotEmpty() }

            assertTrue(
                checkNotNull(session).html.contains("typed"),
                "the edit reached the document: " + checkNotNull(session).html,
            )

            assertEquals(1, dispatched.size, "the edit is dispatched once: $dispatched")
            assertTrue(
                dispatched.single().contains("typed"),
                "the dispatch carries the edit that was made first: $dispatched",
            )
        }

    @Test
    fun `a flush in the same frame as the last keystroke writes what the user sees`() =
        runIsolatedComposeTest {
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

            awaitTag(EDITOR_TAG).performTextInput("typed")

            // The same frame: the observation has not run yet, so a save that
            // waits for it would write the text from before the last keystroke.
            checkNotNull(session).flush()

            waitForIdle()

            assertEquals(
                1,
                dispatched.size,
                "the flush dispatches once, and the observation does not repeat it: $dispatched",
            )
            assertTrue(
                dispatched.single().contains("typed"),
                "the flush carries the text the user sees: $dispatched",
            )
        }

    @Test
    fun `a flush in the same frame as a formatting change writes what the editor shows`() =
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

            val html = dispatched.singleOrNull() ?: ""
            assertTrue(html.contains("Hello"), "the text is still there: $html")
            assertTrue(html != "<p>Hello</p>", "the formatting reached the document: $html")

            waitForIdle()

            assertEquals(1, dispatched.size, "the observation does not repeat it: $dispatched")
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

            awaitTag(EDITOR_TAG).performTextInput("typed")
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.isNotEmpty() }

            assertEquals(1, dispatched.size, "the edit is dispatched once: $dispatched")
            assertTrue(checkNotNull(session).canUndo, "the edit is something to undo")
            assertFalse(checkNotNull(session).canRedo, "an edit clears the way back")

            checkNotNull(session).undo()
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.size > 1 }

            assertEquals(2, dispatched.size, "the undo reaches the owner: $dispatched")
            assertEquals("<p>Hello</p>", dispatched.last(), "the undo took the document back")
            assertFalse(checkNotNull(session).canUndo, "there is nothing before the edit")
            assertTrue(checkNotNull(session).canRedo, "what was undone can be done again")

            checkNotNull(session).redo()
            waitUntil(timeoutMillis = TIMEOUT_MS) { dispatched.size > 2 }

            assertEquals(3, dispatched.size, "the redo reaches the owner: $dispatched")
            assertTrue(dispatched.last().contains("typed"), "the redo brought the edit back")
            assertTrue(checkNotNull(session).canUndo, "the redone edit is something to undo again")
            assertFalse(checkNotNull(session).canRedo, "there is nothing after the redo")
        }

    private companion object {
        /** The editor's tag, so that a test can type into it. */
        const val EDITOR_TAG = "rich_editor"

        /** How long a test waits for the owner to hear about a change. */
        const val TIMEOUT_MS = 5_000L

        /** How many frames a stopped clock is moved before the test gives up. */
        const val MAX_FRAMES = 100
    }

    /**
     * Moves the clock until [condition] holds.
     *
     * The observation runs on the frame clock, so a change that was made while the
     * clock was stopped is delivered when the clock moves again. The frames are
     * moved one by one and their number is bounded: a change that never arrives
     * fails the test instead of hanging it.
     */
    @OptIn(ExperimentalTestApi::class)
    private fun DesktopComposeUiTest.awaitFrames(condition: () -> Boolean) {
        repeat(MAX_FRAMES) {
            if (condition()) return
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }
        assertTrue(condition(), "the change never reached the owner")
    }
}
