package com.singularity.todo.core.ui.rich

import androidx.compose.ui.text.TextRange
import com.fleeksoft.ksoup.Ksoup
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The link insertion of the shared editing session.
 *
 * The library refuses a collapsed selection — `addLinkToSelection` returns without
 * touching the text — so a caret used to swallow the link: the dialog closed, the
 * document stayed as it was, and nothing on the screen said so.
 *
 * These tests pin the three cases. A caret gets the link, written at the caret; a
 * selection keeps the text it had and becomes the link; a link that is already
 * there keeps its visible text and only changes its address. Removing the link
 * keeps the text as well.
 *
 * Everything goes through the session's own surface: the toolbar calls the
 * session, and a test that called the library would pass while the toolbar's path
 * was broken. The assertions are about structure — the link is an anchor with an
 * address and a visible text — and not about the bytes the serialiser writes.
 */
@Tag("fast")
class EditorSessionLinkTest {
    @Test
    fun `a caret gets the link, written at the caret`() {
        val session = session("<p>Hello world</p>")

        session.select(TextRange(5)) // the caret is inside the word
        session.insertLink(url = "https://example.com", text = "https://example.com")

        val document = Ksoup.parse(session.html)
        val link = assertNotNull(document.selectFirst("a"), "the link is gone: ${session.html}")
        assertEquals("https://example.com", link.attr("href"), "the address is gone")
        assertEquals("https://example.com", link.text(), "the visible text is gone")
        // The text went in where the caret was, not at the end of the note.
        assertTrue(
            document.body().text().contains("Hellohttps://example.com world"),
            "the link was written at the caret: ${document.body().text()}",
        )
    }

    @Test
    fun `a caret in an empty note gets the link`() {
        val session = session("")

        session.select(TextRange(0))
        session.insertLink(url = "https://example.com", text = "https://example.com")

        assertNotNull(Ksoup.parse(session.html).selectFirst("a"), "the link is gone: ${session.html}")
    }

    @Test
    fun `a selection becomes the link and keeps its text`() {
        val session = session("<p>Hello world</p>")

        session.select(TextRange(0, 5)) // "Hello" is selected
        session.insertLink(url = "https://example.com", text = "https://example.com")

        val document = Ksoup.parse(session.html)
        val link = assertNotNull(document.selectFirst("a"), "the link is gone: ${session.html}")
        assertEquals("https://example.com", link.attr("href"), "the address is gone")
        assertEquals("Hello", link.text(), "the selected text is the link")
        // The address was not written into the note: the selected text is the link.
        assertEquals("Hello world", document.body().text())
    }

    @Test
    fun `an existing link is updated and keeps its visible text`() {
        val session = session("""<p><a href="https://old.example">Hello</a> world</p>""")

        session.select(TextRange(0, 5)) // the whole link is selected
        session.insertLink(url = "https://new.example", text = "https://new.example")

        val document = Ksoup.parse(session.html)
        val link = assertNotNull(document.selectFirst("a"), "the link is gone: ${session.html}")
        assertEquals("https://new.example", link.attr("href"), "the address is gone")
        assertEquals("Hello", link.text(), "the visible text is gone")
        assertFalse(session.html.contains("https://old.example"), "the old address stayed in the note")
        assertEquals("Hello world", document.body().text())
    }

    @Test
    fun `removing the link keeps the visible text`() {
        val dispatched = mutableListOf<String>()
        val session =
            EditorSession.over("""<p><a href="https://example.com">Hello</a> world</p>""") { html ->
                dispatched += html
            }

        session.select(TextRange(0, 5))
        session.apply(EditorAction.RemoveLink)

        val document = Ksoup.parse(session.html)
        assertFalse(session.html.contains("href="), "the link formatting stayed in the note")
        assertEquals("Hello world", document.body().text(), "the visible text is gone")
        assertTrue(dispatched.isNotEmpty(), "the removal reaches the draft: $dispatched")
        assertFalse(dispatched.last().contains("href="), "the draft holds no link any more")
    }

    @Test
    fun `the link reaches the draft`() {
        val dispatched = mutableListOf<String>()
        val session = EditorSession.over("<p>Hello world</p>") { html -> dispatched += html }

        session.select(TextRange(5))
        session.insertLink(url = "https://example.com", text = "https://example.com")

        assertTrue(dispatched.isNotEmpty(), "the link reaches the draft: $dispatched")
        val link = assertNotNull(Ksoup.parse(dispatched.last()).selectFirst("a"), "the draft holds no link")
        assertEquals("https://example.com", link.attr("href"), "the draft holds the wrong address")
    }

    /** A session over [html] that dispatches to nowhere — the draft is not under test here. */
    private fun session(html: String): EditorSession = EditorSession.over(html) { }
}
