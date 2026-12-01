package com.singularity.todo.core.linkpreview

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The first external address of a note body.
 *
 * The markup is what the editor produced, so the cases are the shapes that markup
 * comes in: an internal link first, an address the user typed as text rather than as
 * an anchor, a href the parser has to decode, a document that was never closed.
 */
@Tag("fast")
class HtmlPreviewUrlsTest {
    @Test
    fun `the first external anchor is the one previewed`() {
        assertEquals(
            "https://example.com/a",
            HtmlPreviewUrls.firstExternal("<p>see <a href=\"https://example.com/a\">a</a></p>"),
        )
    }

    @Test
    fun `several external anchors answer with the first one`() {
        assertEquals(
            "https://example.com/first",
            HtmlPreviewUrls.firstExternal(
                "<p><a href=\"https://example.com/first\">one</a> and " +
                    "<a href=\"https://example.com/second\">two</a></p>",
            ),
        )
    }

    @Test
    fun `an internal link before an external one is skipped`() {
        assertEquals(
            "https://example.com/a",
            HtmlPreviewUrls.firstExternal(
                "<p><a href=\"note://abc\">a note</a> then <a href=\"https://example.com/a\">a page</a></p>",
            ),
        )
    }

    @Test
    fun `a body with only internal links has no external address`() {
        assertNull(
            HtmlPreviewUrls.firstExternal(
                "<p><a href=\"note://abc\">a note</a> <a href=\"task://def\">a task</a></p>",
            ),
        )
    }

    @Test
    fun `an address that is not a page is not previewed`() {
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"javascript:void(0)\">go</a></p>"))
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"data:text/plain,hi\">go</a></p>"))
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"mailto:me@example.com\">mail</a></p>"))
    }

    @Test
    fun `a relative reference is not an address`() {
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"/page\">a page</a></p>"))
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"www.example.com\">a page</a></p>"))
    }

    @Test
    fun `an address written as text is not an anchor`() {
        assertNull(HtmlPreviewUrls.firstExternal("<p>https://example.com/a</p>"))
    }

    @Test
    fun `an empty body has no address`() {
        assertNull(HtmlPreviewUrls.firstExternal(""))
        assertNull(HtmlPreviewUrls.firstExternal("   "))
        assertNull(HtmlPreviewUrls.firstExternal("<p>no links here</p>"))
    }

    @Test
    fun `malformed markup still yields its address`() {
        assertEquals(
            "https://example.com/a",
            HtmlPreviewUrls.firstExternal("<p>text <a href=\"https://example.com/a\">link"),
        )
        assertEquals(
            "https://example.com/a",
            HtmlPreviewUrls.firstExternal("<p><b><a href=\"https://example.com/a\">link</p></b>"),
        )
    }

    @Test
    fun `an escaped href is read as the address it stands for`() {
        assertEquals(
            "https://example.com/a?x=1&y=2",
            HtmlPreviewUrls.firstExternal("<p><a href=\"https://example.com/a?x=1&amp;y=2\">link</a></p>"),
        )
    }

    @Test
    fun `a single quoted href is read like a double quoted one`() {
        assertEquals(
            "https://example.com/a",
            HtmlPreviewUrls.firstExternal("<p><a href='https://example.com/a'>link</a></p>"),
        )
    }

    @Test
    fun `a malformed address is skipped rather than repaired`() {
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"https://\">link</a></p>"))
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"https://exa mple\">link</a></p>"))
        assertNull(HtmlPreviewUrls.firstExternal("<p><a href=\"\">link</a></p>"))
    }

    @Test
    fun `a malformed address does not hide the next one`() {
        assertEquals(
            "https://example.com/b",
            HtmlPreviewUrls.firstExternal(
                "<p><a href=\"https://\">broken</a> <a href=\"https://example.com/b\">fine</a></p>",
            ),
        )
    }
}
