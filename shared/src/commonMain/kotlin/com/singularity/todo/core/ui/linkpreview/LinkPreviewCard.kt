package com.singularity.todo.core.ui.linkpreview

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.LocalPreviewImage
import com.singularity.todo.core.linkpreview.PreviewUrls
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.TouchTarget
import okio.Path.Companion.toPath

/**
 * The gap above the card and the padding inside it.
 *
 * The card's own token rather than a feature's: a preview card is shown under a task
 * and under a note, and neither feature's spacing may own it.
 */
private val CardPadding = 8.dp
private val CoverMaxHeight = 144.dp
private val CoverDecodeWidth = 640.dp
private const val COVER_ASPECT_RATIO = 2.5f

/**
 * Compact publisher metadata with a landscape cover when its cached file decodes.
 *
 * ## What it always is
 *
 * A compact card: the site's name, the page's title, a short description and — when
 * there is one — a picture. Every field but the title is optional, and a page that gave
 * only a title is still a card. The URL itself is never shown here: it is already in the
 * text above, and printing it twice is noise.
 *
 * ## What it is when there is nothing to show
 *
 * Nothing at all. [LinkPreviewState.None] and [LinkPreviewState.Unavailable] draw no
 * node: a failed fetch is not a broken card, and an address that could not be read is
 * still tappable in the text above. [LinkPreviewState.Loading] is a thin progress line
 * rather than an empty box, so the space a card will take does not appear and then
 * shift.
 *
 * ## The picture
 *
 * Loaded from the local file the cache wrote, never from the remote address: the page
 * chose that address, and the app fetched it through the guarded path. A file that is
 * missing or will not decode leaves only the compact text row.
 *
 * @param state what the preview holds for the address.
 * @param onOpen opens the address outside the app.
 * @param onHide dismisses the card for this address. The text is untouched.
 */
@Composable
fun LinkPreviewCard(
    state: LinkPreviewState,
    onOpen: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        LinkPreviewState.None, LinkPreviewState.Unavailable, LinkPreviewState.Hidden -> {
            Unit
        }

        LinkPreviewState.Loading -> {
            LinearProgressIndicator(
                modifier =
                    modifier
                        .fillMaxWidth()
                        .padding(top = CardPadding)
                        .testTag(TestTags.LINK_PREVIEW_LOADING),
            )
        }

        is LinkPreviewState.Ready -> {
            ReadyCard(
                ready = state,
                onOpen = onOpen,
                onHide = onHide,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun ReadyCard(
    ready: LinkPreviewState.Ready,
    onOpen: () -> Unit,
    onHide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val preview = ready.preview
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = CardPadding)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onOpen)
                .testTag(TestTags.LINK_PREVIEW),
    ) {
        ready.image?.let { image ->
            key(image) { PreviewCover(image) }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PreviewText(
                site = preview.siteName ?: PreviewUrls.host(preview.url),
                title = preview.displayTitle,
                description = preview.description,
                modifier = Modifier.weight(1f).padding(CardPadding),
            )
            IconButton(
                onClick = onHide,
                modifier = Modifier.size(TouchTarget.MinSize).testTag(TestTags.LINK_PREVIEW_HIDE),
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Hide preview",
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PreviewCover(image: LocalPreviewImage) {
    val context = LocalPlatformContext.current
    val density = LocalDensity.current
    val request =
        remember(image, context, density) {
            ImageRequest
                .Builder(context)
                // A filesystem path stays local even when the network fetcher is installed in Coil.
                .data(image.path.toPath())
                .size(with(density) { CoverDecodeWidth.roundToPx() }, with(density) { CoverMaxHeight.roundToPx() })
                // The preview cache may overwrite this path on refresh.
                .memoryCachePolicy(CachePolicy.DISABLED)
                .build()
        }
    val painter = rememberAsyncImagePainter(request, contentScale = ContentScale.Crop)
    val state by painter.state.collectAsState()
    if (state is AsyncImagePainter.State.Success) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Image(
                painter = painter,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height((maxWidth / COVER_ASPECT_RATIO).coerceAtMost(CoverMaxHeight))
                        .testTag(TestTags.LINK_PREVIEW_IMAGE),
            )
        }
    }
}

@Composable
private fun PreviewText(
    site: String,
    title: String,
    description: String?,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        if (site.isNotBlank()) {
            Text(
                text = site,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(TestTags.LINK_PREVIEW_SITE),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag(TestTags.LINK_PREVIEW_TITLE),
        )
        if (!description.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(TestTags.LINK_PREVIEW_DESCRIPTION),
            )
        }
    }
}
