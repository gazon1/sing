package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.TextRange
import com.fleeksoft.ksoup.Ksoup
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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
 * ## What the test drives
 *
 * The test holds a session and an owner, and nothing else. The document is
 * changed through the session's own actions — select, apply, insertLink,
 * replaceContent, flush, undo, redo — and the result is read from the HTML the
 * owner was given. The editor library's own state is not built here: the session
 * keeps it private, and a test that built it would be testing the library
 * instead of the session.
 *
 * The assertions are about **structure**, not bytes: the library is free to
 * serialise equivalent HTML differently, and the owner only cares that the
 * heading is still a heading and the text is still the text.
 *
 * What the owner *hears* about a change that arrives through the editor widget
 * — a keystroke — is the observation's business, and it is tested where the
 * observation runs: see `RichTextSessionUiTest`.
 */
@Tag("fast")
class EditorSessionTest {
    @Test
    fun `the loaded content is the baseline and is not dispatched`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.flush()

        assertTrue(dispatched.isEmpty(), "the load is not an edit: $dispatched")
    }

    @Test
    fun `the normalised content is the baseline and is not dispatched`() {
        val dispatched = mutableListOf<String>()
        // Not the canonical shape the editor serialises: the library normalises
        // what it is given, and the baseline has to be the normalised form — the
        // form a later flush compares against.
        val session = session("Hello", dispatched)

        assertNotEquals("Hello", session.html, "the library normalised the content")

        session.flush()

        assertTrue(dispatched.isEmpty(), "the load is not an edit: $dispatched")
    }

    @Test
    fun `a formatting change reaches the owner and keeps the text`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.Bold)

        assertEquals(1, dispatched.size, "the formatting reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.single())
        val bold = assertNotNull(document.selectFirst("b"), "the owner has no bold text: ${dispatched.single()}")
        assertEquals("Hello", bold.text(), "the bold text is the text that was there")
        assertEquals("Hello", document.body().text(), "the formatting left the text alone")
    }

    @Test
    fun `a heading reaches the owner and keeps the text`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.H1)

        assertEquals(1, dispatched.size, "the heading reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.single())
        val heading = assertNotNull(document.selectFirst("h1"), "the owner has no heading: ${dispatched.single()}")
        assertEquals("Hello", heading.text(), "the heading holds the text that was there")
    }

    @Test
    fun `a list reaches the owner and keeps the text`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.Bullet)

        assertEquals(1, dispatched.size, "the list reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.single())
        assertEquals(
            listOf("Hello"),
            document.select("ul li").map { it.text() },
            "the list item holds the text that was there: ${dispatched.single()}",
        )
    }

    @Test
    fun `an alignment reaches the owner and keeps the text`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.AlignCenter)

        assertEquals(1, dispatched.size, "the alignment reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.single())
        val paragraph =
            assertNotNull(document.selectFirst("p"), "the owner has no paragraph: ${dispatched.single()}")
        assertTrue(
            paragraph.attr("style").contains("center") || paragraph.attr("align").contains("center"),
            "the alignment reached the owner: ${dispatched.single()}",
        )
        assertEquals("Hello", paragraph.text(), "the alignment left the text alone")
    }

    @Test
    fun `an external replacement is not echoed back as an edit`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.replaceContent("<p>Rewritten</p>")
        session.flush()

        assertTrue(dispatched.isEmpty(), "a rewrite is not a user edit: $dispatched")
        assertEquals("<p>Rewritten</p>", session.html, "the session shows the new content")
    }

    @Test
    fun `an edit after a replacement reaches the owner with the new document`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.replaceContent("<p>Rewritten</p>")
        session.select(TextRange(0, 9))
        session.apply(EditorAction.Bold)

        assertEquals(1, dispatched.size, "the edit reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.single())
        assertEquals("Rewritten", document.body().text(), "the owner has the new document")
    }

    @Test
    fun `the same content is dispatched only once`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.select(TextRange(0, 5))
        session.apply(EditorAction.Bold)
        session.flush()

        assertEquals(1, dispatched.size, "a flush does not repeat itself: $dispatched")
    }

    @Test
    fun `undo and redo follow the history`() {
        val session = session("<p>Hello</p>", mutableListOf())

        assertFalse(session.canUndo, "a session that has not been edited has nothing to undo")
        assertFalse(session.canRedo, "a session that has not been undone has nothing to redo")

        session.insertLink(url = "https://example.com", text = "example.com")
        val afterTheEdit = session.html

        assertTrue(session.canUndo, "an edit is something to undo")
        assertFalse(session.canRedo, "an edit clears the way back")

        session.undo()

        assertNotEquals(afterTheEdit, session.html, "undo takes the document back a step")
        assertTrue(session.canRedo, "what was undone can be done again")

        session.redo()

        assertEquals(afterTheEdit, session.html, "redo takes the document forward")
        assertFalse(session.canRedo, "there is nothing after the redo")
        assertTrue(session.canUndo, "the redone edit is something to undo again")
    }

    @Test
    fun `an external replacement leaves no history behind it`() {
        // The content that came from outside is not the user's edit, and the user
        // must not be able to undo their way back to the text that was there
        // before it: the replacement is a new document as far as the history is
        // concerned.
        val session = session("<p>Hello</p>", mutableListOf())
        session.insertLink(url = "https://example.com", text = "example.com")
        assertTrue(session.canUndo, "the edit before the replacement is something to undo")

        session.replaceContent("<p>From elsewhere</p>")

        assertFalse(session.canUndo, "the replacement starts a new history")
        assertFalse(session.canRedo, "the replacement leaves nothing to redo")
    }

    @Test
    fun `another document starts with an empty history`() {
        val first = session("<p>Hello</p>", mutableListOf())
        first.insertLink(url = "https://example.com", text = "example.com")
        assertTrue(first.canUndo)

        val second = session("<p>Another</p>", mutableListOf())

        assertFalse(second.canUndo, "a new document has no history of its own")
        assertEquals("<p>Another</p>", second.html)
    }

    @Test
    fun `emptiness follows the text`() {
        val session = session("", mutableListOf())
        assertTrue(session.isEmpty, "a document without text is empty")

        session.replaceContent("<p>Hello</p>")

        assertFalse(session.isEmpty, "a document with text is not empty")
    }

    /** A session over a document with [html], dispatching every change to [dispatched]. */
    private fun session(
        html: String,
        dispatched: MutableList<String>,
    ): EditorSession = EditorSession.over(html) { dispatched += it }
}
