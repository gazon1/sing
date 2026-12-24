package com.singularity.todo.feature.notes.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.PendingSyncMarker
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.displaySnippet
import com.singularity.todo.feature.notes.displayTitle
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.untitled_note

/**
 * Internal card content — title, pin icon, preview, word count.
 * Both [NoteCard] and [SwipeableNoteCard][com.singularity.todo.feature.notes.SwipeableNoteCard]
 * use this to avoid duplicating the rendering logic.
 *
 * Includes its own [Card] and the `noteItem` identity tag; it omits only the click
 * handler [NoteCard] adds — the shape a caller that must not be tappable wants
 * (the theme preview in Settings).
 */
@Composable
internal fun NoteCardContent(
    note: Note,
    isSelected: Boolean,
    modifier: Modifier = Modifier,
) {
    val untitled = stringResource(Res.string.untitled_note)
    val displayTitle = remember(note, untitled) { note.displayTitle(untitled) }
    val previewText = remember(note, displayTitle) { note.displaySnippet() }
    val noteColor = note.color
    val containerColor =
        when {
            isSelected -> MaterialTheme.colorScheme.primaryContainer
            note.isFolder -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
            noteColor != null -> Color(noteColor.value).copy(alpha = 0.15f)
            else -> MaterialTheme.colorScheme.surface
        }
    Card(
        // Identity tag, for tests that already hold a NoteId (see desktopApp's
        // NotesScreenTest).
        //
        // This is the *merged* node: a Material3 Card is a Surface, and a Surface
        // merges its descendants. The node therefore keeps this tag and swallows
        // every tag below it — a tag on the inner Row is visible in the unmerged
        // tree only, which no end-to-end test can address. The title-based tag
        // lives on the item's outer node instead; see `SwipeableNoteCard`.
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(TestTags.noteItem(note.id.value)),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Body: title + pin icon + preview
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (note.isPinned) {
                        Icon(
                            imageVector = Icons.Default.PushPin,
                            contentDescription = "Pinned",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier =
                                Modifier
                                    .size(16.dp)
                                    .padding(start = 4.dp),
                        )
                    }
                }
                if (previewText.isNotBlank()) {
                    Text(
                        text = previewText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            PendingSyncMarker(DocType.Note, note.id.value)
            // Trailing: word count
            Column(horizontalAlignment = Alignment.End) {
                if (note.wordCount > 0) {
                    Text(
                        text = "${note.wordCount} words",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Card representation of a single note. Stateless — every piece of behavior is
 * supplied via [onClick] (whole-row tap).
 *
 * Supports slot customization via [body] and [trailing] parameters following
 * Material 3 naming convention (`body` for main content, `trailing` for meta/actions).
 *
 * The identity tag is on the Card, which is the *merged* node: a Material3 Card is a
 * Surface, and a Surface merges its descendants, so this tag survives while every tag
 * below it does not. A caller that also needs a title-based tag has to put it on a node
 * *outside* the card — the modifier here is applied to the card itself.
 *
 * @param body    Main content slot — rendered inside the [Card].
 * @param trailing Meta slot — rendered inside the [Card], after [body].
 */
@Composable
fun NoteCard(
    note: Note,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    isSelected: Boolean = false,
    modifier: Modifier = Modifier,
    body: @Composable RowScope.() -> Unit = { DefaultNoteCardBody(note, isSelected) },
    trailing: @Composable RowScope.() -> Unit = { DefaultNoteCardTrailing(note) },
) {
    val noteColor = note.color
    Card(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(TestTags.noteItem(note.id.value))
                .clickable(onClick = onClick, role = Role.Button),
        colors =
            CardDefaults.cardColors(
                containerColor =
                    when {
                        isSelected -> MaterialTheme.colorScheme.primaryContainer
                        note.isFolder -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.3f)
                        noteColor != null -> Color(noteColor.value).copy(alpha = 0.15f)
                        else -> MaterialTheme.colorScheme.surface
                    },
            ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            body()
            PendingSyncMarker(DocType.Note, note.id.value)
            trailing()
        }
    }
}

/**
 * Default body content for [NoteCard] — title with optional pin indicator and preview text.
 */
@Composable
internal fun RowScope.DefaultNoteCardBody(
    note: Note,
    isSelected: Boolean,
) {
    val untitled = stringResource(Res.string.untitled_note)
    val displayTitle = remember(note, untitled) { note.displayTitle(untitled) }
    val previewText = remember(note, displayTitle) { note.displaySnippet() }
    Column(modifier = Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = displayTitle,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (note.isPinned) {
                Icon(
                    imageVector = Icons.Default.PushPin,
                    contentDescription = "Pinned",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier =
                        Modifier
                            .size(16.dp)
                            .padding(start = 4.dp),
                )
            }
        }
        if (previewText.isNotBlank()) {
            Text(
                text = previewText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Default trailing content for [NoteCard] — word count.
 */
@Composable
internal fun DefaultNoteCardTrailing(note: Note) {
    Column(horizontalAlignment = Alignment.End) {
        if (note.wordCount > 0) {
            Text(
                text = "${note.wordCount} words",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
