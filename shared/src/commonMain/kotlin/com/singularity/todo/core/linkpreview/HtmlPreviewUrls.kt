package com.singularity.todo.core.linkpreview

import com.fleeksoft.ksoup.Ksoup

/**
 * External web addresses in a piece of HTML.
 *
 * ## What it is for
 *
 * [PreviewUrls.firstIn] answers the question for plain text — a task title, a line of
 * prose. A rich description or note body holds anchors, so the question has
 * to be asked of the markup.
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
 * The markup is only read.
 */
object HtmlPreviewUrls {
    /**
     * The first external address in [html], in document order, or null when it has none.
     *
     * @param html the markup to scan, as the editor serialized it.
     */
    fun firstExternal(html: String): String? = allExternal(html).firstOrNull()

    /** Absolute web anchors in document order, using the editor's serialized HTML. */
    fun allExternal(html: String): Sequence<String> {
        if (html.isBlank()) return emptySequence()
        val document = Ksoup.parse(html, "")
        return document
            .select("a[href]")
            .asSequence()
            .mapNotNull { it.attribute("href")?.value }
            .mapNotNull(PreviewUrls::absoluteWebAddress)
    }
}
