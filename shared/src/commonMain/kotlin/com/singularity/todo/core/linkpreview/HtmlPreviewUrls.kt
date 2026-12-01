package com.singularity.todo.core.linkpreview

import com.fleeksoft.ksoup.Ksoup

/**
 * The first external web address in a piece of HTML.
 *
 * ## What it is for
 *
 * [PreviewUrls.firstIn] answers the question for plain text — a task title, a line of
 * prose. A note body is rich text, and its addresses are anchors, so the question has
 * to be asked of the markup. This asks it of the markup and answers it the same way:
 * the address a preview shows.
 *
 * ## What counts
 *
 * An anchor whose `href` is an **absolute** `http`/`https` address. Everything else
 * names something a preview cannot fetch:
 *
 * - an internal link (`note://…`, `task://…`) points inside the app;
 * - `javascript:`, `data:` and `mailto:` are not pages;
 * - a relative reference (`/page`, `www.example.com`) names nothing on its own.
 *
 * A malformed address is skipped, not repaired: the address is what the user wrote,
 * and a preview of something else would be a lie.
 *
 * ## Why the markup is read with Ksoup
 *
 * Reading HTML needs an HTML parser. A regular expression cannot tell an attribute
 * from a text that looks like one, and it cannot recover from malformed markup — and
 * the editor's own output is not guaranteed to be tidy. Ksoup is already a dependency
 * of this module, the same one that reads a page's metadata, so this adds no parser
 * of its own.
 *
 * The markup is only read. The note's own rendering path is untouched.
 */
object HtmlPreviewUrls {
    /**
     * The first external address in [html], in document order, or null when it has none.
     *
     * @param html the markup to scan, as the editor serialized it.
     */
    fun firstExternal(html: String): String? {
        if (html.isBlank()) return null
        val document = Ksoup.parse(html, "")
        return document
            .select("a[href]")
            .asSequence()
            .mapNotNull { it.attribute("href")?.value }
            .mapNotNull { webAddress(it) }
            .firstOrNull()
    }

    /**
     * [href] as an address a preview may fetch, or null when it is not one.
     *
     * The scheme is required as text: `href="example.com"` is a relative reference,
     * not an address, and reading it as one would fetch the wrong thing.
     */
    private fun webAddress(href: String): String? {
        val candidate = href.trim()
        val scheme =
            when {
                candidate.startsWith(HTTP, ignoreCase = true) -> HTTP
                candidate.startsWith(HTTPS, ignoreCase = true) -> HTTPS
                else -> return null
            }
        // The authority is required: `https://` names no host, and a page without a
        // host is nothing to fetch. Checked here rather than left to the URL parser,
        // which is lenient enough to read an empty authority as one.
        val authority = candidate.substring(scheme.length).takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty()) return null
        // A space inside an address means the markup was not an address at all.
        if (candidate.any { it.isWhitespace() }) return null
        // The shared rule for what an address is: it parses, and it has a host.
        return candidate.takeIf { PreviewUrls.host(it).isNotBlank() }
    }

    private const val HTTP = "http://"
    private const val HTTPS = "https://"
}
