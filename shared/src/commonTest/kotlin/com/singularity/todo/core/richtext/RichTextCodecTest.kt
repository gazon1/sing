package com.singularity.todo.core.richtext

import com.fleeksoft.ksoup.Ksoup
import com.mohamedrejeb.richeditor.model.RichTextState
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

        val heading = assertNotNull(Ksoup.parse(html).selectFirst("h1"), "the heading is gone: $html")
        assertEquals("Title", heading.text(), "the heading holds its text")
    }

    @Test
    fun `a list keeps its items`() {
        val html = RichTextCodec.markdownToHtml("- one\n- two")

        val document = Ksoup.parse(html)
        assertNotNull(document.selectFirst("ul"), "the list is gone: $html")
        assertEquals(listOf("one", "two"), document.select("ul li").map { it.text() }, "the items are gone")
    }

    @Test
    fun `an ordered list keeps its items`() {
        val html = RichTextCodec.markdownToHtml("1. one\n2. two")

        val document = Ksoup.parse(html)
        assertNotNull(document.selectFirst("ol"), "the ordered list is gone: $html")
        assertEquals(listOf("one", "two"), document.select("ol li").map { it.text() }, "the items are gone")
    }

    @Test
    fun `inline formatting keeps its marks`() {
        val html = RichTextCodec.markdownToHtml("**bold** and *italic*")

        val document = Ksoup.parse(html)
        assertEquals("bold", assertNotNull(document.selectFirst("b"), "the bold is gone: $html").text())
        assertEquals("italic", assertNotNull(document.selectFirst("i"), "the italic is gone: $html").text())
    }

    @Test
    fun `an entity survives the conversion`() {
        val html = RichTextCodec.markdownToHtml("Tom & Jerry")

        assertContains(html, "Tom &amp; Jerry")
        assertEquals("Tom & Jerry", Ksoup.parse(html).body().text(), "the entity reads back as an ampersand")
    }

    @Test
    fun `unicode survives the conversion`() {
        val html = RichTextCodec.markdownToHtml("Привет мир")

        assertEquals("Привет мир", Ksoup.parse(html).body().text(), "the text is gone: $html")
    }

    @Test
    fun `an internal link keeps its address`() {
        val html = RichTextCodec.markdownToHtml("[Roadmap](note://n1)")

        val link = assertNotNull(Ksoup.parse(html).selectFirst("a"), "the link is gone: $html")
        assertEquals("note://n1", link.attr("href"), "the address is gone")
        assertEquals("Roadmap", link.text(), "the visible text is gone")
    }

    @Test
    fun `a task link keeps its address`() {
        val html = RichTextCodec.markdownToHtml("[Task](task://t1)")

        val link = assertNotNull(Ksoup.parse(html).selectFirst("a"), "the link is gone: $html")
        assertEquals("task://t1", link.attr("href"), "the address is gone")
        assertEquals("Task", link.text(), "the visible text is gone")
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

        assertContains(markdown, "[Roadmap](note://n1)")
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
        assertEquals("", Ksoup.parse(RichTextCodec.markdownToHtml("")).body().text(), "an empty document has no text")
    }

    @Test
    fun `the html of a simple document is the document`() {
        val html = RichTextCodec.markdownToHtml("**bold**")

        assertEquals("bold", assertNotNull(Ksoup.parse(html).selectFirst("b"), "the bold is gone: $html").text())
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

        val document = Ksoup.parse(back)
        assertEquals("Title", assertNotNull(document.selectFirst("h1"), "the heading is gone: $back").text())
        assertEquals("bold", assertNotNull(document.selectFirst("b"), "the bold is gone: $back").text())
        assertEquals("italic", assertNotNull(document.selectFirst("i"), "the italic is gone: $back").text())
        assertEquals(listOf("one", "two"), document.select("ul li").map { it.text() }, "the items are gone: $back")
        val link = assertNotNull(document.selectFirst("a"), "the link is gone: $back")
        assertEquals("note://n1", link.attr("href"), "the address is gone")
        assertEquals("Roadmap", link.text(), "the visible text is gone")
    }

    @Test
    fun `the structure survives a round trip from html through markdown and back`() {
        // HTML is what is stored, Markdown is a projection of it. A projection
        // that loses the structure of the document it was made from is a lossy
        // projection, so the structure has to come back.
        val html =
            "<h1>Title</h1>" +
                "<p><b>bold</b> and <i>italic</i></p>" +
                "<ul><li>one</li><li>two</li></ul>" +
                "<p><a href=" + QUOTE + "note://n1" + QUOTE + ">Roadmap</a></p>"

        val back = RichTextCodec.markdownToHtml(RichTextCodec.htmlToMarkdown(html))

        val document = Ksoup.parse(back)
        assertEquals("Title", assertNotNull(document.selectFirst("h1"), "the heading is gone: $back").text())
        assertEquals("bold", assertNotNull(document.selectFirst("b"), "the bold is gone: $back").text())
        assertEquals("italic", assertNotNull(document.selectFirst("i"), "the italic is gone: $back").text())
        assertEquals(listOf("one", "two"), document.select("ul li").map { it.text() }, "the items are gone: $back")
        val link = assertNotNull(document.selectFirst("a"), "the link is gone: $back")
        assertEquals("note://n1", link.attr("href"), "the address is gone")
        assertEquals("Roadmap", link.text(), "the visible text is gone")
    }

    @Test
    fun `an entity survives the round trip through the editor`() {
        // The entity is a fact about the text, and the editor is the thing that
        // carries the text between the document and its HTML. A serialiser that
        // dropped it would show the reader a different word.
        val back = RichTextState().apply { setHtml("<p>Tom &amp; Jerry</p>") }.toHtml()

        assertEquals("Tom & Jerry", Ksoup.parse(back).body().text(), "the entity read back as something else: $back")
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
