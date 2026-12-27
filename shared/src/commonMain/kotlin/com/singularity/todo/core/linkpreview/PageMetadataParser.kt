package com.singularity.todo.core.linkpreview

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element

/**
 * The metadata a page publishes about itself.
 *
 * @property title the page's title, or null when it states none.
 * @property description the page's own description, or null.
 * @property siteName what the publisher calls itself, or null.
 * @property imageUrl the preview image, already resolved to an absolute address.
 */
data class PageMetadata(val title: String?, val description: String?, val siteName: String?, val imageUrl: String?)

/**
 * Reads a page's own description of itself out of its HTML.
 *
 * ## What is the parser's job, and what is this file's
 *
 * The *markup* is [Ksoup]'s: which tag holds which attribute, what a malformed tag
 * means, how an entity is decoded, what attribute order and quoting are allowed.
 * Those have answers the HTML standard already writes down, and a hand-rolled scanner
 * only approximates them.
 *
 * The *policy* is this file's, because it is a decision about previews and not about
 * HTML:
 *
 * 1. Title: first usable value from `og:title`, `twitter:title`, `<title>`, then `meta[name=title]`.
 * 2. Description: first usable value from `og:description`, `twitter:description`, then `meta[name=description]`.
 * 3. Image: Open Graph image groups in document order, then `twitter:image`, then `twitter:image:src`.
 *    Within a group, the first valid HTTPS `og:image:secure_url` after its `og:image` is preferred.
 *    A new `og:image` starts a new group. A secure URL before the first image is unpaired.
 *    Within each Twitter key, the first valid URL wins.
 * 4. Site name: `og:site_name`; the card falls back to the page's host.
 *
 * For text, Ksoup reads the first declaration of each key. Blank declarations
 * fall through to the next source. Relative images use the first usable HTTP(S)
 * `<base href>` in the parsed head, resolved against the final response URL.
 * The final response URL is the fallback. Canonical identifies the publisher's
 * preferred page address and has no role in resource resolution.
 *
 * ## What it deliberately does not do
 *
 * It reads the page's head and nothing else — no body text, no scripts, nothing that
 * would make it a reader. A page is untrusted input and the only thing that leaves
 * here is a handful of strings. `ksoup-network` is not on the classpath on purpose:
 * the fetch is our own guarded client's business, and a second network path would be
 * a second place the address checks could be forgotten.
 */
object PageMetadataParser {
    /**
     * Reads [html] against the page's own address [baseUrl].
     *
     * @param html the page's source, as fetched.
     * @param baseUrl the address the page was finally served from, after redirects.
     *   It serves as the fallback document base.
     */
    fun parse(
        html: String,
        baseUrl: String,
    ): PageMetadata =
        runCatching { readHead(Ksoup.parse(html, baseUrl).head(), baseUrl) }
            .getOrElse { PageMetadata(null, null, null, null) }

    private fun readHead(
        head: Element,
        baseUrl: String,
    ): PageMetadata {
        // Template contents do not participate in the document head.
        head.select("template").remove()
        val meta = Ksoup.parseMetaData(head)
        // Use the raw hrefs so an unusable base cannot override the response URL.
        val base =
            head.select("base[href]").firstNotNullOfOrNull { resolveWebReference(it.attr("href"), baseUrl) }
                ?: baseUrl
        return PageMetadata(
            title = firstText(meta.ogTitle, meta.twitterTitle, meta.htmlTitle, meta.title),
            description = firstText(meta.ogDescription, meta.twitterDescription, meta.description),
            siteName = clean(meta.ogSiteName),
            imageUrl = openGraphImage(head, base) ?: twitterImage(head, base),
        )
    }

    private fun openGraphImage(
        head: Element,
        base: String,
    ): String? {
        // MetaData flattens OG to one image, losing the structured property's association.
        var inGroup = false
        var image: String? = null
        for (tag in head.select("meta[property=og:image], meta[property=og:image:secure_url]")) {
            if (tag.attr("property").equals("og:image", ignoreCase = true)) {
                if (image != null) return image
                inGroup = true
                image = resolveWebReference(tag.attr("content"), base)
            } else if (inGroup) {
                val secure = resolveWebReference(tag.attr("content"), base)
                if (secure?.startsWith("https://", ignoreCase = true) == true) return secure
            }
        }
        return image
    }

    private fun twitterImage(
        head: Element,
        base: String,
    ): String? =
        sequenceOf("twitter:image", "twitter:image:src").firstNotNullOfOrNull { key ->
            head
                .select("meta[name=$key], meta[property=$key]")
                .firstNotNullOfOrNull { resolveWebReference(it.attr("content"), base) }
        }

    private fun resolveWebReference(
        raw: String,
        base: String,
    ): String? {
        val reference = raw.trim()
        if (reference.isEmpty() || INVALID_REFERENCE.containsMatchIn(reference)) return null
        // Ktor's relative resolver can inherit a host from an empty authority. Check
        // the written authority before resolving, and let the fetcher judge the result.
        val prefix = reference.takeWhile { it !in "/?#" }
        if (':' in prefix && !WEB_SCHEME.containsMatchIn(reference)) return null
        val webReference = WEB_SCHEME.replaceFirst(reference, "")
        if (webReference.startsWith("//")) {
            val authority = webReference.drop(2).takeWhile { it !in "/?#" }
            if (!validAuthority(authority)) return null
        }
        // Ktor merges query parameters into the builder. Only fragment-only references
        // inherit the base query, and a reference never inherits the base fragment.
        val document = base.substringBefore('#')
        val resolutionBase = if (reference.startsWith('#')) document else document.substringBefore('?')
        return PreviewUrls
            .resolve(reference, resolutionBase)
            ?.let(PreviewUrls::absoluteWebAddress)
            ?.takeIf { validAuthority(it.substringAfter("://").takeWhile { char -> char !in "/?#" }) }
    }

    private fun validAuthority(authority: String): Boolean {
        if (authority.isEmpty() || authority.startsWith(':') || '@' in authority) return false
        if (!authority.startsWith('[')) {
            return REG_NAME.matches(authority.substringBefore(':'))
        }
        val literal = authority.substringAfter('[').substringBefore(']', "")
        val suffix = authority.substringAfter(']', "")
        return ':' in literal && PublicAddresses.isLiteral(literal) && (suffix.isEmpty() || suffix.startsWith(':'))
    }

    private fun firstText(vararg candidates: String?): String? = candidates.firstNotNullOfOrNull(::clean)

    /**
     * A field as the card shows it: trimmed, with runs of whitespace collapsed.
     *
     * The parser has already decoded the entities, so this is only about the shape a
     * sentence takes when it has been wrapped across lines in the source.
     */
    private fun clean(raw: String?): String? = raw?.trim()?.replace(WHITESPACE, " ")?.takeIf { it.isNotEmpty() }

    private val WHITESPACE = Regex("""\s+""")
    private val INVALID_REFERENCE = Regex("""[\s\p{Cc}\\<>"]|%(?![0-9a-fA-F]{2})""")
    private val REG_NAME = Regex("""(?:[a-zA-Z0-9._~!$&'()*+,;=-]|%[0-9a-fA-F]{2}|[^\x00-\x7f])+""")
    private val WEB_SCHEME = Regex("^https?:(?=//)", RegexOption.IGNORE_CASE)
}
