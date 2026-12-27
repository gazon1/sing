package com.singularity.todo.core.ui.linkpreview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.ui.text.rememberAppUriHandler

/**
 * The link preview, wired to the app's own address handling.
 *
 * ## Why the address is resolved here and not in the card
 *
 * The card draws what it is given; opening an address is the app's business, and the
 * app already has one way to do it — [rememberAppUriHandler], which sends a web address
 * out of the app and an internal one where it belongs. A card that called the platform
 * URI handler directly would be a second path that could drift.
 *
 * ## The local image
 *
 * The picture was downloaded through the guarded fetcher and stored on disk, so the card
 * is given a local path. It never points the image loader at the remote address: that
 * address came from the page, and letting the loader request it would bypass the SSRF
 * check the page itself went through. The repository supplies the current local file
 * with the preview state.
 *
 * ## Who dismisses it
 *
 * The dismissal is a callback and not a decision: this component shows the preview and
 * says when it was dismissed, and the surface that owns the preview decides what that
 * means — a task hides its own card, a note will hide its own.
 *
 * @param state what the preview holds.
 * @param onHide dismisses the card for the address.
 */
@Composable
fun LinkPreview(
    state: LinkPreviewState,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uriHandler = rememberAppUriHandler()
    LinkPreviewCard(
        state = state,
        onOpen = {
            val url = (state as? LinkPreviewState.Ready)?.preview?.url ?: return@LinkPreviewCard
            uriHandler.openUri(url)
        },
        onHide = onHide,
        modifier = modifier,
    )
}
