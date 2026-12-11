package com.singularity.todo.core.linkpreview

import io.ktor.client.HttpClient

/**
 * The client a link preview fetches through.
 *
 * ## Why it is not the shared client
 *
 * The address check that closes DNS rebinding has to run **when the connection is
 * made**, not only before it: [PageFetcher] resolves a name and judges the answer,
 * but the engine resolves it again to connect, and a DNS answer that changed in
 * between reaches an address nobody judged. The engine's DNS hook is the one place
 * that sees the address actually used, so it is where the judgement has to live.
 *
 * That hook is engine configuration, and the shared client is process-wide: pinning
 * it there would also pin calendar sync, the AI client and image loading to a
 * link-preview policy. So link previews get their own client, with their own pool,
 * carrying the shared timeout policy and a DNS hook that returns only
 * [PublicAddresses]-vetted addresses.
 *
 * Host, SNI and certificate verification are untouched: only the socket address is
 * chosen here, and both engines keep presenting the original hostname.
 */
internal expect fun createLinkPreviewHttpClient(): HttpClient

/**
 * [resolved] when every address it contains may be reached for [host], else empty.
 *
 * Empty is a refusal the engine turns into "no address to connect to" — the socket
 * never opens. It is empty rather than an exception so both engines fail the same
 * way without this code depending on either engine's exception type.
 */
internal fun vetAddresses(
    host: String,
    resolved: List<String>,
): List<String> = if (PublicAddresses.isFetchable(host, resolved)) resolved else emptyList()
