package com.singularity.todo.core.linkpreview

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which address a piece of text previews, and what it is cached under.
 *
 * The cases are the ones that actually occur: a link in a sentence, two links on one
 * line, an internal link beside a web one, and the same page reached with and without
 * a fragment.
 */
@Tag("fast")
class PreviewUrlsTest {
    @Test
    fun `the first web address in the text is the one previewed`() {
        assertEquals(
            "https://example.com/a",
            PreviewUrls.firstIn("Read https://example.com/a and https://example.org/b"),
        )
    }

    @Test
    fun `an empty text previews nothing`() {
        assertNull(PreviewUrls.firstIn(""))
    }

    @Test
    fun `a text with no address previews nothing`() {
        assertNull(PreviewUrls.firstIn("Buy milk"))
    }

    @Test
    fun `an internal link is never previewed`() {
        assertNull(PreviewUrls.firstIn("See task://abc for the details"))
    }

    @Test
    fun `an internal link before a web link does not hide the web link`() {
        assertEquals(
            "https://example.com/a",
            PreviewUrls.firstIn("task://abc then https://example.com/a"),
        )
    }

    @Test
    fun `a web link before an internal link is the one previewed`() {
        assertEquals(
            "https://example.com/a",
            PreviewUrls.firstIn("https://example.com/a then task://abc"),
        )
    }

    @Test
    fun `a www address is previewed as https`() {
        assertEquals("https://www.example.com/x", PreviewUrls.firstIn("see www.example.com/x"))
    }

    @Test
    fun `a trailing full stop is not part of the address`() {
        assertEquals("https://example.com/a", PreviewUrls.firstIn("read https://example.com/a."))
    }

    @Test
    fun `a closing bracket with no partner is not part of the address`() {
        assertEquals("https://example.com/a", PreviewUrls.firstIn("read https://example.com/a]"))
    }

    @Test
    fun `a closing bracket that belongs to the sentence is kept`() {
        // The bracket opened before the address, so it is not the address's — dropping it
        // would leave the sentence unbalanced.
        assertEquals("https://example.com/a", PreviewUrls.firstIn("read (https://example.com/a)"))
    }

    @Test
    fun `an address without a scheme is not previewed`() {
        assertNull(PreviewUrls.firstIn("read example.com/a"))
    }

    @Test
    fun `a number is not an address`() {
        assertNull(PreviewUrls.firstIn("3.14 and 2.5.6 and file.txt"))
    }

    @Test
    fun `an unsupported scheme is not previewed`() {
        assertNull(PreviewUrls.firstIn("ftp://example.com/a"))
    }

    @Test
    fun `a malformed web address is not previewed`() {
        // The detector matches what a reader would call an address; `https://` with
        // nothing after it is not one, so there is nothing to preview.
        assertNull(PreviewUrls.firstIn("read https://"))
    }

    @Test
    fun `the cache key drops the fragment and lowercases scheme and host`() {
        assertEquals(
            "https://example.com/a?b=1",
            PreviewUrls.keyOf("HTTPS://Example.COM/a?b=1#section"),
        )
    }

    @Test
    fun `the cache key keeps the query, because it names a different page`() {
        assertTrue(PreviewUrls.keyOf("https://e.com/?id=1") != PreviewUrls.keyOf("https://e.com/?id=2"))
    }

    @Test
    fun `the cache key keeps the path's case, because paths are case-sensitive`() {
        assertTrue(PreviewUrls.keyOf("https://e.com/A") != PreviewUrls.keyOf("https://e.com/a"))
    }

    @Test
    fun `the host is the authority without its port or credentials`() {
        assertEquals("example.com", PreviewUrls.host("https://user:secret@example.com:8443/x"))
    }

    @Test
    fun `a string with no scheme has no host`() {
        // `Url("example.com/x")` parses to host `localhost` — an address nobody wrote.
        // A host is only reported for an address that names one.
        assertEquals("", PreviewUrls.host("example.com/x"))
    }

    @Test
    fun `an ipv6 literal's host is the address without its brackets`() {
        assertEquals("::1", PreviewUrls.host("https://[::1]/x"))
        assertEquals("2606:4700::1", PreviewUrls.host("https://[2606:4700::1]:8080/x"))
    }

    @Test
    fun `a relative image address is resolved against the page`() {
        // A relative reference keeps the page's directory: `https://example.com/post/1`
        // sits in `/post/`, so `img/a.png` is `/post/img/a.png` (RFC 3986 §5.2).
        assertEquals(
            "https://example.com/post/img/a.png",
            PreviewUrls.resolve("img/a.png", "https://example.com/post/1"),
        )
        assertEquals(
            "https://example.com/img/a.png",
            PreviewUrls.resolve("/img/a.png", "https://example.com/post/1"),
        )
        assertEquals(
            "https://cdn.example.com/a.png",
            PreviewUrls.resolve("//cdn.example.com/a.png", "https://example.com/post/1"),
        )
    }

    @Test
    fun `an absolute image address is kept as it is`() {
        assertEquals(
            "https://cdn.example.com/a.png",
            PreviewUrls.resolve("https://cdn.example.com/a.png", "https://example.com/"),
        )
    }

    @Test
    fun `a path that climbs is resolved, not concatenated`() {
        // `../a.png` from `/post/deep/1` steps out of `/post/deep/`, not out of the host.
        assertEquals(
            "https://example.com/post/a.png",
            PreviewUrls.resolve("../a.png", "https://example.com/post/deep/1"),
        )
        assertEquals(
            "https://example.com/a.png",
            PreviewUrls.resolve("../../a.png", "https://example.com/post/deep/1"),
        )
    }

    @Test
    fun `a query-only reference keeps the page's path`() {
        assertEquals("https://example.com/p?a=1", PreviewUrls.resolve("?a=1", "https://example.com/p"))
    }

    @Test
    fun `a fragment-only reference keeps the page's path`() {
        assertEquals("https://example.com/p#top", PreviewUrls.resolve("#top", "https://example.com/p"))
    }

    @Test
    fun `the host of an address with credentials is the real host`() {
        // `https://evil.com@127.0.0.1/` connects to 127.0.0.1, so the SSRF check must
        // judge 127.0.0.1 — which is what `host` returns.
        assertEquals("127.0.0.1", PreviewUrls.host("https://evil.com@127.0.0.1/x"))
    }

    @Test
    fun `a blank reference resolves to nothing`() {
        assertNull(PreviewUrls.resolve("   ", "https://example.com/"))
    }

    @Test
    fun `a default port is not part of the key`() {
        // `https://e.com:443/a` and `https://e.com/a` are the same page; one entry.
        assertEquals(PreviewUrls.keyOf("https://e.com/a"), PreviewUrls.keyOf("https://e.com:443/a"))
        assertEquals(PreviewUrls.keyOf("http://e.com/a"), PreviewUrls.keyOf("http://e.com:80/a"))
    }

    @Test
    fun `a non-default port is part of the key`() {
        assertTrue(PreviewUrls.keyOf("https://e.com:8443/a") != PreviewUrls.keyOf("https://e.com/a"))
    }

    @Test
    fun `a repeated slash is part of the address`() {
        // `/a//b` and `/a/b` are two resources on a server that distinguishes them. Only
        // `.` and `..` are normalised; an empty segment stays.
        assertEquals("https://e.com/a//b", PreviewUrls.resolve("/a//b", "https://e.com/root"))
        assertEquals("https://e.com/a//b", PreviewUrls.resolve("https://e.com/a//b", "https://e.com/x"))
    }

    @Test
    fun `dot segments are removed and empty segments kept`() {
        assertEquals("https://e.com/a/b", PreviewUrls.resolve("/a/./b", "https://e.com/root"))
        assertEquals("https://e.com/a/b", PreviewUrls.resolve("/a/x/../b", "https://e.com/root"))
        assertEquals("https://e.com/a//c", PreviewUrls.resolve("/a//b/../c", "https://e.com/root"))
    }

    @Test
    fun `climbing above the root stays at the root`() {
        // The slash before the first segment is the root, not a segment `..` may remove.
        // Popping it produced `https://example.coma` — the host glued to the path.
        assertEquals("https://example.com/a", PreviewUrls.resolve("/../a", "https://example.com/root"))
        assertEquals("https://example.com/a", PreviewUrls.resolve("../../a", "https://example.com/root"))
        assertEquals("https://example.com/a", PreviewUrls.resolve("/../../a", "https://example.com/"))
    }

    @Test
    fun `a trailing dot segment keeps its directory slash`() {
        // RFC 3986 §5.2.4 replaces `/.` and `/..` with `/`: both name a directory.
        assertEquals("https://e.com/a/", PreviewUrls.resolve("/a/.", "https://e.com/root"))
        assertEquals("https://e.com/", PreviewUrls.resolve("/a/..", "https://e.com/root"))
        assertEquals("https://e.com/", PreviewUrls.resolve("/..", "https://e.com/root"))
    }
}
