package com.singularity.todo.core.ui.rich

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import com.fleeksoft.ksoup.Ksoup
import com.singularity.todo.core.richtext.RichTextCodec
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Highlights in the session.
 *
 * A highlight is presentation: a range of the text that is drawn over. It is
 * not part of the document, so it changes nothing about the document — not the
 * HTML the owner holds, not the Markdown the note projects, not the history the
 * user undoes, and not the fact that the owner is told about anything.
 *
 * These are the invariants that make a find-in-note bar safe to have: a search
 * that rewrote the note would be a search that loses work.
 */
@Tag("fast")
class EditorSessionHighlightTest {
    @Test
    fun `a highlight does not change the document`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello world</p>", dispatched)
        val before = session.html

        session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Red)))
        session.flush()

        assertTrue(dispatched.isEmpty(), "a highlight is not an edit: $dispatched")
        assertEquals(before, session.html, "the document is the document")
    }

    @Test
    fun `a highlight is not a step in the history`() {
        val session = session("<p>Hello world</p>", mutableListOf())

        session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Red)))

        assertFalse(session.canUndo, "a highlight is not something to undo")
        assertFalse(session.canRedo, "a highlight is not something to redo")
    }

    @Test
    fun `an edit after a highlight still reaches the owner`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello</p>", dispatched)

        session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Red)))
        session.select(TextRange(0, 5))
        session.apply(EditorAction.Bold)

        assertTrue(dispatched.isNotEmpty(), "the edit reaches the owner: $dispatched")
        val document = Ksoup.parse(dispatched.last())
        assertEquals("Hello", document.body().text(), "the edit kept the text")
    }

    @Test
    fun `the highlights leave with the content they were drawn over`() {
        val session = session("<p>Hello world</p>", mutableListOf())

        session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Red)))
        session.replaceContent("<p>A different document</p>")

        // The ranges were ranges in the text that was there before; the text is
        // a different one now, and a range that meant one thing would mean
        // another thing. The feature that drew them draws them again if it wants
        // them there.
        val highlights = session.highlights
        assertTrue(highlights.isEmpty(), "the highlights of the old text are gone: $highlights")
    }

    @Test
    fun `clearing the highlights leaves the document alone`() {
        val dispatched = mutableListOf<String>()
        val session = session("<p>Hello world</p>", dispatched)
        val before = session.html

        session.setHighlights(listOf(EditorHighlight(TextRange(0, 5), Color.Red)))
        session.clearHighlights()
        session.flush()

        assertTrue(dispatched.isEmpty(), "a highlight is not an edit: $dispatched")
        assertEquals(before, session.html, "the document is the document")
    }

    @Test
    fun `highlights over text and code preserve a reversed selection and both projections`() {
        val dispatched = mutableListOf<String>()
        val session =
            session("<p><b>hello</b></p><pre><code class=\"language-kotlin\">hello()</code></pre>", dispatched)
        val before = session.html
        val markdown = RichTextCodec.htmlToMarkdown(before)
        val selected = TextRange(5, 1)
        session.select(selected)
        val codeStart = session.text.lastIndexOf("hello")

        session.setHighlights(
            listOf(
                EditorHighlight(TextRange(0, 5), Color.Red),
                EditorHighlight(TextRange(codeStart, codeStart + 5), Color.Yellow),
            ),
        )
        session.flush()
        assertEquals(selected, session.selection)
        assertEquals(before, session.html)
        assertEquals(markdown, RichTextCodec.htmlToMarkdown(session.html))
        assertFalse(session.canUndo)

        session.clearHighlights()
        session.flush()
        assertEquals(selected, session.selection)
        assertTrue(dispatched.isEmpty())
    }

    /** A session over a document with [html], dispatching every change to [dispatched]. */
    private fun session(
        html: String,
        dispatched: MutableList<String>,
    ): EditorSession = EditorSession.over(html) { dispatched += it }
}
