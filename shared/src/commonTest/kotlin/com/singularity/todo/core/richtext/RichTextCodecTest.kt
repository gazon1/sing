package com.singularity.todo.core.richtext

import com.mohamedrejeb.richeditor.model.RichTextState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The codec at the rich-text boundary.
 *
 * HTML is the editor's interchange format and the canonical Note body; Markdown
 * is a projection of it. The conversions run through the editor's own serialiser,
 * so what is worth pinning is the **structure** they preserve — a heading stays a
 * heading, a list stays a list, a link stays a link — and not the exact bytes: the
 * serialiser normalises equivalent HTML, and a test that asserted bytes would
 * break on a library bump without anything breaking for the user.
 *
 * The one thing that must not change is the internal link: a `note://` address
 * that survives the conversion is what the backlinks are made of.
 *
 * The codec lives in `core/richtext` and not in `core/ui/rich`: a conversion is
 * not a screen's business, and the Notes domain asks this package for its
 * projections without importing a UI package to get them.
 */
@Tag("fast")
class RichTextCodecTest {
    @Test
    fun `a heading keeps its level`() {
        val html = RichTextCodec.markdownToHtml("# Title")

        assertContains(html, "<h1>Title</h1>")
    }

    @Test
    fun `a list keeps its items`() {
        val html = RichTextCodec.markdownToHtml("- one\n- two")

        assertContains(html, "<ul>")
        assertContains(html, "<li>one</li>")
        assertContains(html, "<li>two</li>")
    }

    @Test
    fun `an ordered list keeps its items`() {
        val html = RichTextCodec.markdownToHtml("1. one\n2. two")

        assertContains(html, "<ol>")
        assertContains(html, "<li>one</li>")
    }

    @Test
    fun `inline formatting keeps its marks`() {
        val html = RichTextCodec.markdownToHtml("**bold** and *italic*")

        assertContains(html, "<b>bold</b>")
        assertContains(html, "<i>italic</i>")
    }

    @Test
    fun `an entity survives the conversion`() {
        val html = RichTextCodec.markdownToHtml("Tom & Jerry")

        assertContains(html, "Tom &amp; Jerry")
    }

    @Test
    fun `unicode survives the conversion`() {
        val html = RichTextCodec.markdownToHtml("Привет мир")

        assertContains(html, "Привет мир")
    }

    @Test
    fun `an internal link keeps its address`() {
        val html = RichTextCodec.markdownToHtml("[Roadmap](note://n1)")

        assertContains(html, "href=" + QUOTE + "note://n1" + QUOTE)
        assertContains(html, ">Roadmap</a>")
    }

    @Test
    fun `markdown comes back with the structure it went in with`() {
        val markdown =
            RichTextCodec.htmlToMarkdown(
                "<h1>Title</h1><p><b>bold</b> and <i>italic</i></p><ul><li>one</li></ul>",
            )

        assertContains(markdown, "# Title")
        assertContains(markdown, "**bold**")
        assertContains(markdown, "*italic*")
        assertContains(markdown, "- one")
    }

    @Test
    fun `an internal link comes back as a link`() {
        val html =
            "<p><a href=" + QUOTE + "note://n1" + QUOTE + " target=" + QUOTE + "_blank" + QUOTE + ">Roadmap</a></p>"

        val markdown = RichTextCodec.htmlToMarkdown(html)

        assertContains(markdown, "note://n1")
        assertContains(markdown, "Roadmap")
    }

    @Test
    fun `the html survives a round trip`() {
        val html = RichTextCodec.markdownToHtml("# Title\n\n**bold** and *italic*\n\n- one")

        val back = RichTextCodec.htmlToMarkdown(html)

        assertContains(back, "# Title")
        assertContains(back, "**bold**")
        assertContains(back, "- one")
    }

    @Test
    fun `empty content stays empty`() {
        assertTrue(RichTextCodec.htmlToMarkdown("").isBlank(), "no html is no markdown")
        // The serialiser gives an empty document an empty paragraph rather than
        // nothing at all — the editor always has a paragraph to type into.
        assertEquals("<p></p>", RichTextCodec.markdownToHtml(""))
    }

    @Test
    fun `the html of a simple document is the document`() {
        assertEquals("<p><b>bold</b></p>", RichTextCodec.markdownToHtml("**bold**"))
    }

    @Test
    fun `the html survives a round trip through the editor`() {
        // The document is stored as HTML, so the HTML has to survive the editor:
        // a structure the editor supports must not be lost on the way in and out.
        // The assertions are semantic — the serialiser normalises equivalent HTML,
        // and a test that asserted bytes would break on a library bump.
        val html =
            "<h1>Title</h1>" +
                "<p><b>bold</b> and <i>italic</i></p>" +
                "<ul><li>one</li><li>two</li></ul>" +
                "<p><a href=" + QUOTE + "note://n1" + QUOTE + ">Roadmap</a></p>"

        val back = RichTextState().apply { setHtml(html) }.toHtml()

        assertContains(back, "<h1>Title</h1>")
        assertContains(back, "<b>bold</b>")
        assertContains(back, "<i>italic</i>")
        assertContains(back, "<ul>")
        assertContains(back, "<li>one</li>")
        assertContains(back, "href=" + QUOTE + "note://n1" + QUOTE)
        assertContains(back, ">Roadmap</a>")
    }

    @Test
    fun `an entity survives the round trip through the editor`() {
        // The entity is a fact about the text, and the editor is the thing that
        // carries the text between the document and its HTML. A serialiser that
        // dropped it would show the reader a different word.
        val back = RichTextState().apply { setHtml("<p>Tom &amp; Jerry</p>") }.toHtml()

        assertContains(back, "Tom")
        assertContains(back, "Jerry")
        assertContains(back, "&amp;")
    }

    @Test
    fun `malformed html is converted and keeps its text`() {
        // A body that arrives from a sync, a backup or a paste is not always well
        // formed. The conversion must not throw, and it must not lose the text it
        // can read.
        val markdown = RichTextCodec.htmlToMarkdown("<p>Unclosed <b>bold</p>")

        assertContains(markdown, "Unclosed")
        assertContains(markdown, "bold")
    }

    private companion object {
        /** The quote the serialiser writes its attributes with. */
        const val QUOTE = "\""
    }
}
