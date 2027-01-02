package com.singularity.todo.core.linkpreview

import io.ktor.http.Url

/**
 * What makes an address previewable, read off the address as it is written.
 *
 * ## Why this is a separate file
 *
 * [PreviewUrls] answers *which* address of a text previews and what it is cached
 * under. This object answers a different question: whether the address that was
 * written is one the app may fetch at all. The two are kept apart because the
 * answers are used at different moments — one when a card is built, the other
 * before anything leaves the process — and because the second question has to be
 * answerable without side effects: it is asked before the name is looked up, so a
 * refusal costs no DNS query.
 *
 * ## The order the questions are asked in
 *
 * The shape of an address is Ktor's business and this file does not parse it a
 * second time: the one parser is [parse] below, and it is the same parser the
 * cache key uses. What this file adds is the *rules* — which schemes may be
 * previewed, that the authority must name a host, that credentials are refused —
 * and the rules are asked in the order that refuses the cheapest thing first.
 */
internal object PreviewAddress {
    /**
     * [url] as Ktor reads it, or null when it is not an address this file will use.
     *
     * The scheme is required, and it is required as *text*, not as something Ktor
     * infers: `Url("example.com/x")` parses to host `localhost` with scheme `http`,
     * which is an address nobody wrote and a host the address check would then judge.
     * Requiring the `//` in the input means a string without an authority is refused
     * rather than parsed into someone else's idea of one.
     */
    fun parse(url: String): Url? =
        runCatching {
            Url(url).takeIf { url.contains("://") }
        }.getOrNull()

    /**
     * Whether [url] carries credentials.
     *
     * Ktor's own answer is the user and the password it parsed out of the authority —
     * the shape of the answer, not a guess about it. The raw mark is checked as well:
     * an address may carry the mark of credentials and no credential (`https://@host/`),
     * and an address that *looks* like it carries credentials is refused rather than
     * guessed about — the same fail-closed answer the fetch takes for the credentials
     * themselves.
     */
    fun carriesCredentials(url: String): Boolean {
        val parsed = parse(url) ?: return false
        if (!parsed.user.isNullOrEmpty() || !parsed.password.isNullOrEmpty()) return true
        return authority(url).contains('@')
    }

    /** The authority of [url] as it is written — the part between `//` and the path. */
    fun authority(url: String): String {
        val afterScheme = url.substringAfter("://", "")
        val withoutPath = afterScheme.substringBefore('/')
        val withoutQuery = withoutPath.substringBefore('?')
        return withoutQuery.substringBefore('#')
    }

    /**
     * Whether [url] names a host **as it is written**.
     *
     * Ktor fills a default host in for an address whose authority names none:
     * `https://` and `http://:8080/x` are both read by Ktor as the host
     * `localhost`, and a lookup of that name is a question about an address nobody
     * wrote. So the question is asked of the **text** — the authority, without its
     * credentials and without its port — and an authority that names no host is
     * refused before anything is looked up.
     *
     * The port is what follows the last colon, and the brackets of an IPv6 literal
     * are not a port: `[::1]:8443` names the host `::1`.
     */
    fun namesHost(url: String): Boolean {
        val authority = authority(url)
        if (authority.isEmpty()) return false
        val host = authority.substringAfterLast('@').substringBeforeLast(':')
        return host.isNotEmpty()
    }
}
