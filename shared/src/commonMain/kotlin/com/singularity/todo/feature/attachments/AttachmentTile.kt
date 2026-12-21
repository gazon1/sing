package com.singularity.todo.feature.attachments

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.attachments.Attachment
import com.singularity.todo.core.ui.formatFileSize
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.feature.attachments.preview.AttachmentPreviewSamples

/**
 * One row in an attachment list.
 *
 * @param onOpen invoked when the row itself is tapped. `null` renders a plain, inert
 *   row with no ripple and no click semantics — a URL attachment is a link with no file
 *   behind it, so it has nothing to open, and a tappable-looking row that goes nowhere
 *   is the defect this whole change is about.
 * @param onDelete always invoked; the delete affordance is not optional because every
 *   attachment in this list can be removed.
 */
@Composable
fun AttachmentTile(
    attachment: Attachment,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .then(
                    if (onOpen != null) {
                        Modifier.clickable(onClick = onOpen, role = Role.Button)
                    } else {
                        Modifier
                    },
                ).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Icon/thumbnail
        when {
            attachment.isImage -> {
                AttachmentThumbnail(
                    localPath = attachment.localPath,
                    remoteUrl = attachment.remoteUrl,
                    modifier = Modifier.size(40.dp),
                )
            }

            else -> {
                Icon(
                    imageVector =
                        when {
                            attachment.isUrl -> Icons.Default.Link
                            else -> Icons.Default.Description
                        },
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Title, and the URL under it when the attachment has a title of its own.
        //
        // The tile showed one line — the title — and a titled link lost its URL
        // completely: "Example Article" told the user what the link was called and
        // nothing about where it went. The sheet has always shown both, so the
        // same attachment read differently in the two places it appears.
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = attachment.displayTitle,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val url = attachment.url
            if (attachment.title.isNotBlank() && url != null) {
                Text(
                    text = url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // File size (for file attachments)
        if (attachment.fileSizeBytes > 0) {
            Text(
                text = formatFileSize(attachment.fileSizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.width(8.dp))
        }

        // Delete
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = "Delete attachment",
                tint = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AttachmentTileFileLightPreview() =
    PreviewThemed(darkTheme = false) {
        AttachmentTile(
            attachment =
                AttachmentPreviewSamples.attachment(
                    type = com.singularity.todo.core.attachments.AttachmentType.File,
                    title = "quarterly-report.pdf",
                ),
            onDelete = {},
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AttachmentTileUrlDarkPreview() =
    PreviewThemed(darkTheme = true) {
        AttachmentTile(
            attachment =
                AttachmentPreviewSamples.attachment(
                    type = com.singularity.todo.core.attachments.AttachmentType.Url,
                    title = "https://example.com/article",
                ),
            onDelete = {},
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun AttachmentTileImagePurpleDarkPreview() =
    PreviewThemed(
        darkTheme = true,
        accent = com.singularity.todo.core.ui.theme.SingularityAccents.Purple,
    ) {
        AttachmentTile(
            attachment =
                AttachmentPreviewSamples.attachment(
                    type = com.singularity.todo.core.attachments.AttachmentType.Image,
                    title = "screenshot.png",
                ),
            onDelete = {},
        )
    }
