package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import com.mohamedrejeb.richeditor.model.RichTextState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The session's contract with the document it owns.
 *
 * The session sits between the editor library and a feature that keeps the
 * document. Three things have to be true for that to work, and each of them is a
 * bug when it is not:
 *
 * - the content the session was loaded with is **not** an edit. A load that
 *   dispatches itself writes the document back to its owner on every open, and
 *   the owner saves it as a change nobody made.
 * - a replacement that came from outside is **not** an edit either, and it moves
 *   the baseline with it — otherwise the next keystroke dispatches the text from
 *   before the replacement, and the rewrite is lost.
 * - a change that leaves the text alone — an alignment, a list — **is** an edit.
 *   The old recipe watched the text, so those changes were silent.
 *
 * These are the session's own rules, tested without Compose: the session is a
 * plain object over the library's state, and what it decides — dispatch or not,
 * and with what — does not need a runtime to decide it.
 *
 * ## How the test drives the document
 *
 * The session keeps the library's state private, so the test cannot ask the
 * session for it. It builds the state itself and hands it to the session: the
 * test holds the document and edits it the way a keystroke does — through the
 * library — while the session decides what that edit means.
 */
@Tag("fast")
class EditorSessionTest {
    @Test
    fun `the loaded content is the baseline and is not dispatched`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.session.flush()

        assertTrue(dispatched.isEmpty(), "the load is not an edit: $dispatched")
    }

    @Test
    fun `the normalised content is the baseline and is not dispatched`() {
        val dispatched = mutableListOf<String>()
        // Not the canonical shape the editor serialises: the library normalises
        // what it is given, and the baseline has to be the normalised form — the
        // form a later flush compares against.
        val fixture = fixture("Hello", dispatched)

        assertNotEquals("Hello", fixture.session.html, "the library normalised the content")

        fixture.session.flush()

        assertTrue(dispatched.isEmpty(), "the load is not an edit: $dispatched")
    }

    @Test
    fun `an edit that happens before the first observation is dispatched`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        // The observer has not run yet. The edit is real and must not be lost
        // with the first emission of the flow.
        fixture.state.setHtml("<p>Hello world</p>")
        fixture.session.flush()

        assertEquals(listOf("<p>Hello world</p>"), dispatched)
    }

    @Test
    fun `a formatting-only change is dispatched`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.state.toggleParagraphStyle(ParagraphStyle(textAlign = TextAlign.Center))
        fixture.session.flush()

        assertEquals(1, dispatched.size, "an alignment is an edit: $dispatched")
        assertContains(dispatched.single(), "text-align: center")
        assertEquals("Hello", fixture.state.toText(), "the text itself did not change")
    }

    @Test
    fun `every formatting action is dispatched even when the text does not change`() {
        // The owner has to hear about a change that leaves the characters alone: an
        // alignment, a heading, a list, a span style. A rule that watched the text
        // would have missed every one of them, and the document the owner saved
        // would have been the document before the formatting.
        val formattingActions =
            listOf(
                EditorAction.Bold,
                EditorAction.Italic,
                EditorAction.Underline,
                EditorAction.Strike,
                EditorAction.Code,
                EditorAction.H1,
                EditorAction.H2,
                EditorAction.H3,
                EditorAction.AlignLeft,
                EditorAction.AlignCenter,
                EditorAction.AlignRight,
            )

        formattingActions.forEach { action ->
            val dispatched = mutableListOf<String>()
            val fixture = fixture("<p>Hello</p>", dispatched)

            fixture.session.select(TextRange(0, 5))
            fixture.session.apply(action)

            assertEquals(1, dispatched.size, "$action is an edit: $dispatched")
            assertEquals("Hello", fixture.state.toText(), "$action left the characters alone")
            assertNotEquals(
                "<p>Hello</p>",
                dispatched.single(),
                "$action changed the document",
            )
        }

        // A list is a change of the document as well, and it is the one change that
        // touches the characters: the library writes the list's marker into the
        // text it holds, so "Hello" becomes "• Hello". The point is the same —
        // the owner hears about it.
        val listActions = listOf(EditorAction.Bullet to "<li", EditorAction.Ordered to "<li")

        listActions.forEach { (action, marker) ->
            val dispatched = mutableListOf<String>()
            val fixture = fixture("<p>Hello</p>", dispatched)

            fixture.session.select(TextRange(0, 5))
            fixture.session.apply(action)

            assertEquals(1, dispatched.size, "$action is an edit: $dispatched")
            assertContains(dispatched.single(), marker, message = "$action made a list")
            assertContains(dispatched.single(), "Hello", message = "$action kept the words")
        }
    }

    @Test
    fun `a link over the selection is dispatched`() {
        // A link is a change of the document as well: the characters stay, the
        // document does not.
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.session.select(TextRange(0, 5))
        fixture.session.insertLink(url = "https://example.com", text = "example.com")

        assertEquals(1, dispatched.size, "a link is an edit: $dispatched")
        assertContains(dispatched.single(), "<a", message = "the link is in the document")
        assertEquals("Hello", fixture.state.toText(), "the characters stayed the same")
    }

    @Test
    fun `an external replacement is not echoed back as an edit`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.session.replaceContent("<p>Rewritten</p>")
        fixture.session.flush()

        assertTrue(dispatched.isEmpty(), "a rewrite is not a user edit: $dispatched")
        assertEquals("<p>Rewritten</p>", fixture.session.html, "the session shows the new content")
    }

    @Test
    fun `an edit after a replacement dispatches the new document`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.session.replaceContent("<p>Rewritten</p>")
        fixture.state.setHtml("<p>Rewritten!</p>")
        fixture.session.flush()

        assertEquals(listOf("<p>Rewritten!</p>"), dispatched)
    }

    @Test
    fun `the same content is dispatched only once`() {
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.state.setHtml("<p>Hello world</p>")
        fixture.session.flush()
        fixture.session.flush()

        assertEquals(1, dispatched.size, "a flush does not repeat itself: $dispatched")
    }

    @Test
    fun `undo and redo follow the history`() {
        val fixture = fixture("<p>Hello</p>", mutableListOf())

        assertFalse(fixture.session.canUndo, "a session that has not been edited has nothing to undo")
        assertFalse(fixture.session.canRedo, "a session that has not been undone has nothing to redo")

        fixture.state.addTextAfterSelection("!")
        assertTrue(fixture.session.canUndo, "an edit is something to undo")
        assertFalse(fixture.session.canRedo, "an edit clears the way back")

        fixture.session.undo()
        assertEquals("<p>Hello</p>", fixture.session.html, "undo takes the document back a step")
        assertTrue(fixture.session.canRedo, "what was undone can be done again")
        assertFalse(fixture.session.canUndo, "the only edit is undone, and there is nothing before it")

        fixture.session.redo()
        assertEquals("<p>Hello!</p>", fixture.session.html, "redo takes the document forward")
        assertFalse(fixture.session.canRedo, "there is nothing after the redo")
        assertTrue(fixture.session.canUndo, "the redone edit is something to undo again")
    }

    @Test
    fun `an external replacement leaves no history behind it`() {
        // The content that came from outside is not the user's edit, and the user
        // must not be able to undo their way back to the text that was there
        // before it: the replacement is a new document as far as the history is
        // concerned.
        val fixture = fixture("<p>Hello</p>", mutableListOf())
        fixture.state.addTextAfterSelection("!")
        assertTrue(fixture.session.canUndo, "the edit before the replacement is something to undo")

        fixture.session.replaceContent("<p>From elsewhere</p>")

        assertFalse(fixture.session.canUndo, "the replacement starts a new history")
        assertFalse(fixture.session.canRedo, "the replacement leaves nothing to redo")
    }

    @Test
    fun `another document starts with an empty history`() {
        val first = fixture("<p>Hello</p>", mutableListOf())
        first.state.addTextAfterSelection("!")
        assertTrue(first.session.canUndo)

        val second = fixture("<p>Another</p>", mutableListOf())

        assertFalse(second.session.canUndo, "a new document has no history of its own")
        assertEquals("<p>Another</p>", second.session.html)
    }

    @Test
    fun `emptiness follows the text`() {
        val fixture = fixture("", mutableListOf())
        assertTrue(fixture.session.isEmpty, "a document without text is empty")

        fixture.state.setHtml("<p>Hello</p>")
        assertFalse(fixture.session.isEmpty, "a document with text is not empty")
    }

    @Test
    fun `a block of text that lands at once is dispatched`() {
        // A change that arrives in one piece — a paste, as far as the session is
        // concerned — is dispatched like any other change: the session watches
        // the document, not the way the change got there.
        val dispatched = mutableListOf<String>()
        val fixture = fixture("<p>Hello</p>", dispatched)

        fixture.state.addTextAfterSelection(" and a whole block at once")
        fixture.session.flush()

        assertEquals(1, dispatched.size, "the block is one change: $dispatched")
        assertContains(dispatched.single(), "and a whole block at once")
    }

    /**
     * A session over a document with [html], dispatching every change to
     * [dispatched].
     *
     * The test holds the document — the library's own state — and hands it to the
     * session. The session keeps it private from everyone else; the test is the
     * one that built it, so it still has it.
     */
    private class Fixture(html: String, dispatched: MutableList<String>) {
        /** The document, as the library spells it. The test edits it directly. */
        val state: RichTextState = RichTextState().apply { setHtml(html) }

        /** The session over that document. */
        val session: EditorSession =
            EditorSession.over(state) { dispatched += it }
    }

    /** A session over a document with [html], dispatching every change to [dispatched]. */
    private fun fixture(
        html: String,
        dispatched: MutableList<String>,
    ): Fixture = Fixture(html, dispatched)
}
