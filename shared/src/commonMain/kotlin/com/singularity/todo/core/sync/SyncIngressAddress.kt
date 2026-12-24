package com.singularity.todo.core.sync

import io.ktor.http.Url

/**
 * The address of the binary ingress, and whether it may carry a token.
 *
 * ## What is at stake
 *
 * The ingress is a separate deployment, and the app sends it the caller's own
 * `Authorization` header - the bearer token of the signed-in user. A request
 * that carries that header over plain HTTP hands the user's session to
 * whoever is on the wire, and there is no second copy of the token to fall
 * back to: it is the session itself.
 *
 * So the address is not a free-text field. An address that speaks plain HTTP
 * to somebody else's host is refused, and the only plain HTTP that is allowed
 * is the one that cannot leave the machine: a loopback address, which is what
 * a developer's own ingress is.
 *
 * ## Why the check is in two places
 *
 * The configuration boundary refuses to STORE an address that is not safe,
 * so a bad address never becomes the project's configuration. The transport
 * checks again immediately before it sends, because the address in the store
 * may be older than this build: an app that stored an address under an older
 * version must not start sending tokens to it now.
 *
 * ## What this is not
 *
 * This is not a general URL validator and not a blocklist of dangerous hosts.
 * It answers one question - may this address carry a bearer token - and it
 * answers it from the scheme and the host, not from a name that might resolve
 * somewhere else later.
 *
 * ## The address is a base address
 *
 * The transport appends the path of an operation to this address, so the
 * address names where the ingress LIVES, not one particular request. An
 * address that already carries a query or a fragment cannot be a base: the
 * path would be swallowed by the query, and every request would go to a URL
 * that is not an endpoint. So a query and a fragment are refused here, and
 * a path prefix is not - the prefix is part of where the ingress lives.
 */
object SyncIngressAddress {
    /** The characters a scheme may carry besides letters and digits. */
    private const val SCHEME_MARKS = "+-."

    /**
     * Whether [url] may be sent the caller's bearer token.
     *
     * HTTPS anywhere, and plain HTTP only on a loopback address.
     */
    fun isTransportSafe(url: String): Boolean = refusal(url) == null

    /**
     * Why the address is refused, or null when it is safe.
     *
     * The reason is a sentence a person can act on: the address is either not
     * an address at all, or an address that would carry the token in the open.
     */
    fun refusal(url: String): String? =
        when {
            url.isBlank() -> {
                "the address is empty"
            }

            // A space in an address is either a typo or an attempt to make two
            // readers disagree about where the address ends. Neither is a
            // reason to guess, and a control character is never one.
            url.any { it.isWhitespace() || it.isISOControl() } -> {
                "the address contains whitespace or control characters"
            }

            else -> {
                refusalOf(url)
            }
        }

    /** The reason the address is refused, once it is known to be one address. */
    private fun refusalOf(url: String): String? {
        val normalized = withLowercaseScheme(url)
        if (normalized == null) return "the address has no scheme"
        // The address is a BASE address: the transport appends the path to it.
        // An address that already carries a query or a fragment would swallow
        // that path - the request would go to `/sync/v1/push?token=x` instead
        // of to the endpoint - and the app would keep sending to an address
        // that cannot be reached at all.
        if ('?' in normalized || '#' in normalized) {
            return "the address carries a query or a fragment and is not a base address"
        }
        val scheme = normalized.substringBefore("://")
        val authority =
            normalized
                .substringAfter("://")
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        val host = hostOf(normalized)
        return when {
            authority.isEmpty() -> "the address has no host"

            // Credentials in the address are not a thing an ingress has, and
            // an address that carries them is an address whose host is
            // ambiguous.
            '@' in authority -> "the address carries credentials"

            host == null -> "the address is not a URL"

            scheme == "https" -> null

            scheme == "http" && isLoopback(host) -> null

            scheme == "http" -> "plain HTTP is only allowed on a loopback address"

            else -> "the address must speak HTTPS"
        }
    }

    /** The host of the address, or null when it is not an address at all. */
    private fun hostOf(url: String): String? {
        val parsed = runCatching { Url(url) }.getOrNull() ?: return null
        return parsed.host
            .trim('[', ']')
            .trimEnd('.')
            .lowercase()
            .takeIf { it.isNotEmpty() }
    }

    /**
     * The address with its scheme in lower case, or null when it has none.
     *
     * A scheme is case-insensitive, so `HTTPS://host` is the same address as
     * `https://host` - and it has to be read as the same address, or a reader
     * that only knows the lower-case spelling would see an unknown scheme and
     * a host that is not the one the address names. Lower-casing the scheme
     * before the address is parsed is what keeps the two readings from
     * disagreeing; the host itself is left to the parser.
     */
    private fun withLowercaseScheme(url: String): String? {
        val separator = url.indexOf("://")
        if (separator <= 0) return null
        val scheme = url.substring(0, separator)
        if (!isScheme(scheme)) return null
        return scheme.lowercase() + url.substring(separator)
    }

    /** Whether [text] is a scheme at all - letters, digits and a few marks. */
    private fun isScheme(text: String): Boolean =
        text.isNotEmpty() && text.all { it.isLetterOrDigit() || it in SCHEME_MARKS }

    /**
     * Whether [host] names the machine itself.
     *
     * The loopback range and the two names that stand for it. A request to a
     * loopback address never leaves the machine, which is the only reason a
     * plain HTTP address is allowed at all.
     */
    private fun isLoopback(host: String): Boolean = host == "localhost" || host == "::1" || isLoopbackIpv4(host)

    /** Whether [host] is an IPv4 address in 127.0.0.0/8. */
    private fun isLoopbackIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) {
            return false
        }
        val octets = parts.map { it.toIntOrNull() ?: return false }
        return octets.all { it in 0..255 } && octets[0] == 127
    }
}
