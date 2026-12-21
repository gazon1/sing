// Preview fixtures only: the timestamps are sample data for `@Preview`, not
// behaviour. The rule is right about production code and has nothing to say
// about a hard-coded `Instant` in a composable nobody ships.
@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.links.InternalLinkSchemes
import com.singularity.todo.core.platform.TimeConstants
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.components.sheet.rememberAppSheetState
import com.singularity.todo.core.ui.detail.ConfirmationSheet
import com.singularity.todo.core.ui.linkpreview.LinkPreview
import com.singularity.todo.core.ui.rich.RichTextContent
import com.singularity.todo.core.ui.text.SelectableTextGroup
import com.singularity.todo.core.ui.text.rememberAppUriHandler
import com.singularity.todo.feature.nav.NotesRoute
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.displaySnippet
import com.singularity.todo.feature.notes.displayTitle
import com.singularity.todo.feature.notes.presentation.nav.LocalNotesNavigator
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.viewmodel.NotePreview
import com.singularity.todo.feature.notes.presentation.viewmodel.NotePreviewIntent
import com.singularity.todo.feature.notes.presentation.viewmodel.NotePreviewState
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_cancel
import singularity_todo.shared.generated.resources.action_cannot_be_undone
import singularity_todo.shared.generated.resources.back
import singularity_todo.shared.generated.resources.note_char_count
import singularity_todo.shared.generated.resources.note_delete
import singularity_todo.shared.generated.resources.note_delete_title
import singularity_todo.shared.generated.resources.note_edit
import singularity_todo.shared.generated.resources.note_not_found
import singularity_todo.shared.generated.resources.note_title
import singularity_todo.shared.generated.resources.note_word_count
import singularity_todo.shared.generated.resources.untitled_note
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The sheet that asks whether a note is to be deleted.
 *
 * Every word of it comes from the bundle: the question, the confirmation and
 * the warning that the action cannot be taken back. The warning is the same
 * sentence every destructive confirmation in the app says, so it is one
 * resource and not one per screen — a Russian reader sees the same words
 * whether the note, the view or the profile is what is being deleted.
 *
 * @param onConfirm Called when the deletion is confirmed.
 * @param onDismiss Called when the sheet is dismissed without deleting.
 */
@Composable
fun NoteDeleteConfirmationSheet(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmationSheet(
        title = stringResource(Res.string.note_delete_title),
        message = stringResource(Res.string.action_cannot_be_undone),
        confirmLabel = stringResource(Res.string.note_delete),
        dismissLabel = stringResource(Res.string.action_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

// ─── Overlay state ──────────────────────────────────────────────────────────────

private sealed interface NotePreviewSheet {
    data object DeleteConfirm : NotePreviewSheet

    data object Backlinks : NotePreviewSheet
}

// ─── Screen entry ──────────────────────────────────────────────────────────────

@Composable
fun NotePreviewScreen(
    route: NotesRoute.Preview,
    viewModel: NotePreview = koinViewModel(),
) {
    val navigator = LocalNotesNavigator.current
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val linkPreview by viewModel.linkPreview.collectAsStateWithLifecycle()
    val sheets = rememberOverlayState<NotePreviewSheet>()

    LaunchedEffect(route.noteId) {
        viewModel.onIntent(NotePreviewIntent.Load(route.noteId.value))
    }

    NotePreviewScreenContent(
        state = state,
        linkPreview = linkPreview,
        onBack = { navigator.back() },
        onEdit = { navigator.openEditor(route.noteId) },
        onDelete = { sheets.show(NotePreviewSheet.DeleteConfirm) },
        onBacklinksClick = { sheets.show(NotePreviewSheet.Backlinks) },
        onNavigateToNote = { navigator.openPreview(it) },
        onNavigateToTask = { navigator.openTask(it) },
        onHideLinkPreview = { viewModel.onIntent(NotePreviewIntent.HideLinkPreview) },
    )

    // Delete confirmation sheet
    if (sheets.sheet == NotePreviewSheet.DeleteConfirm) {
        NoteDeleteConfirmationSheet(
            onConfirm = {
                viewModel.onIntent(NotePreviewIntent.Delete)
                sheets.dismissSheet()
                navigator.back()
            },
            onDismiss = { sheets.dismissSheet() },
        )
    }

    // Backlinks sheet
    val loadedState = state as? NotePreviewState.Loaded
    if (sheets.sheet == NotePreviewSheet.Backlinks && loadedState != null) {
        BacklinksSheet(
            backlinks = loadedState.backlinks,
            onNoteSelected = {
                sheets.dismissSheet()
                navigator.openPreview(it)
            },
            onDismiss = { sheets.dismissSheet() },
        )
    }
}

// ─── Content ─────────────────────────────────────────────────────────────────

// A preview is one column of sections; splitting it would only move the lines.
@Suppress("LongMethod")
@Composable
fun NotePreviewScreenContent(
    state: NotePreviewState,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onBacklinksClick: () -> Unit,
    onNavigateToNote: (NoteId) -> Unit,
    onNavigateToTask: (TaskId) -> Unit,
    /** What the preview card shows; [LinkPreviewState.None] when the note has none. */
    linkPreview: LinkPreviewState = LinkPreviewState.None,
    onHideLinkPreview: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.note_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.back))
                    }
                },
                actions = {
                    val loaded = state as? NotePreviewState.Loaded
                    if (loaded != null) {
                        IconButton(
                            onClick = onBacklinksClick,
                            modifier = Modifier.testTag(TestTags.NOTES_BACKLINKS_BUTTON),
                        ) {
                            Icon(Icons.Filled.Link, contentDescription = null)
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (state is NotePreviewState.Loaded) {
                BottomAppBar {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = onEdit,
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .testTag(TestTags.noteAction("edit")),
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(Res.string.note_edit))
                        }
                        OutlinedButton(
                            onClick = onDelete,
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .testTag(TestTags.noteAction("delete")),
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(Res.string.note_delete), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
    ) { padding ->
        RefreshableContent {
            when (state) {
                NotePreviewState.Loading -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(padding),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                NotePreviewState.NotFound -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(padding),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(title = stringResource(Res.string.note_not_found))
                    }
                }

                is NotePreviewState.Loaded -> {
                    val note = state.note
                    val untitled = stringResource(Res.string.untitled_note)
                    val heroTitle = remember(note, untitled) { note.displayTitle(untitled) }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .verticalScroll(rememberScrollState()),
                    ) {
                        // Hero: title
                        Text(
                            text = heroTitle,
                            style = MaterialTheme.typography.headlineMedium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )

                        // Meta chips
                        MetaChipsRow(note = note, modifier = Modifier.padding(horizontal = 16.dp))

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        // Body: read-only RichText with internal link interception
                        val bodyHtml = note.bodyHtml
                        if (bodyHtml.isNullOrBlank()) {
                            Text(
                                text = "No content",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                            )
                        } else {
                            NotePreviewBody(
                                html = bodyHtml,
                                modifier = Modifier.padding(horizontal = 16.dp),
                                onNavigateToNote = onNavigateToNote,
                                onNavigateToTask = onNavigateToTask,
                            )
                        }

                        // The preview of the note's first external link, under the body.
                        //
                        // The card is the shared one — the same component a task shows —
                        // and it draws nothing while there is nothing to show, so it is
                        // only placed when the note names an address at all.
                        if (linkPreview != LinkPreviewState.None) {
                            LinkPreview(
                                state = linkPreview,
                                onHide = onHideLinkPreview,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }

                        Spacer(modifier = Modifier.height(80.dp)) // bottom bar clearance
                    }
                }
            }
        }
    }
}

// ─── Meta Chips ───────────────────────────────────────────────────────────────

/**
 * Read-only metadata strip: when the note was last touched, and its size.
 *
 * These are facts about the note, not actions, so they render as [MetaLabel] rather
 * than as a Chip. Chip is a clickable control by definition and Material draws it with
 * a pressed/ripple affordance; using one for inert text tells the user there is
 * something behind it. The old `SuggestionChip(onClick = {})` did exactly that, on all
 * three of these.
 */
@Composable
private fun MetaChipsRow(
    note: Note,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (note.updatedAt != note.createdAt) {
            MetaLabel(formatRelativeShort(note.updatedAt))
        }
        if (note.wordCount > 0) {
            MetaLabel(pluralStringResource(Res.plurals.note_word_count, note.wordCount, note.wordCount))
        }
        if (note.charCount > 0) {
            MetaLabel(pluralStringResource(Res.plurals.note_char_count, note.charCount, note.charCount))
        }
    }
}

@Composable
private fun MetaLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            Modifier
                .background(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.extraSmall,
                ).padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

// ─── Backlinks Sheet ───────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BacklinksSheet(
    backlinks: ImmutableList<Note>,
    onNoteSelected: (NoteId) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberAppSheetState(initialValue = SheetValue.Hidden)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .padding(bottom = 32.dp),
        ) {
            Text(
                "Backlinks",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            when {
                backlinks.isEmpty() -> {
                    Text(
                        "No backlinks yet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                    )
                }

                else -> {
                    val untitled = stringResource(Res.string.untitled_note)
                    LazyColumn {
                        items(backlinks, key = { it.id.value }) { note ->
                            val backlinkTitle = remember(note, untitled) { note.displayTitle(untitled) }
                            val snippet = remember(note, backlinkTitle) { note.displaySnippet(maxChars = 80) }
                            ListItem(
                                headlineContent = {
                                    Text(
                                        text = backlinkTitle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                supportingContent = {
                                    if (snippet.isNotBlank()) {
                                        Text(
                                            text = snippet,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                leadingContent = {
                                    Icon(
                                        Icons.Filled.Link,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable(role = Role.Button) { onNoteSelected(note.id) },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

// ─── Helpers ─────────────────────────────────────────────────────────────────

@Composable
private fun NotePreviewBody(
    html: String,
    modifier: Modifier = Modifier,
    onNavigateToNote: (NoteId) -> Unit,
    onNavigateToTask: (TaskId) -> Unit,
) {
    // The note body is prose the person wrote, so it is selectable. A link inside it
    // is read by the app's own handler — which is given *this screen's* callbacks, not
    // the app-wide one: a note links to another note, and moving between the two
    // inside the notes graph is this screen's business.
    val appUriHandler =
        rememberAppUriHandler { link ->
            when (link.target.scheme) {
                InternalLinkSchemes.NOTE -> onNavigateToNote(NoteId.fromString(link.target.id))
                InternalLinkSchemes.TASK -> onNavigateToTask(TaskId.fromString(link.target.id))
            }
        }

    androidx.compose.runtime.CompositionLocalProvider(
        LocalUriHandler provides appUriHandler,
    ) {
        SelectableTextGroup {
            // The body is as wide as its text, not as wide as the screen.
            //
            // A text node that spans the screen claims the empty space beside a short
            // line: a tap there is a tap *on the body*, and for a body whose line is a
            // link it is a tap that is not on the link. The visible result is the same
            // either way — the text is left-aligned, and a body that fills the width
            // still fills it — but what the text *is* is smaller, and that is what a
            // selection, a screen reader and an automation see.
            RichTextContent(
                html = html,
                modifier = modifier.width(IntrinsicSize.Max),
            )
        }
    }
}

private fun formatRelativeShort(updatedAt: Instant): String {
    val now = Clock.System.now()
    val diffMs = now.toEpochMilliseconds() - updatedAt.toEpochMilliseconds()
    return when {
        diffMs < 60_000 -> "Just now"
        diffMs < TimeConstants.MILLIS_PER_HOUR -> "${diffMs / 60_000}m ago"
        diffMs < TimeConstants.MILLIS_PER_DAY -> "${diffMs / TimeConstants.MILLIS_PER_HOUR}h ago"
        else -> "${diffMs / TimeConstants.MILLIS_PER_DAY}d ago"
    }
}

// ─── Preview ─────────────────────────────────────────────────────────────────

@Preview
@Composable
private fun NotePreviewLoadingPreview() =
    NotesPreviewWrapper {
        NotePreviewScreenContent(
            state = NotePreviewState.Loading,
            onBack = {},
            onEdit = {},
            onDelete = {},
            onBacklinksClick = {},
            onNavigateToNote = {},
            onNavigateToTask = {},
        )
    }

@Preview
@Composable
private fun NotePreviewLoadedPreview() =
    NotesPreviewWrapper {
        val note =
            Note(
                id = NoteId.fromString("n1"),
                userId = UserId.anonymous,
                title = "Meeting Notes",
                bodyHtml = "<p>Discussed <b>Q4 goals</b> with the team.</p>",
                wordCount = 8,
                charCount = 47,
                createdAt = Clock.System.now(),
                updatedAt = Clock.System.now(),
            )
        NotePreviewScreenContent(
            state =
                NotePreviewState.Loaded(
                    note = note,
                    backlinks = persistentListOf(),
                ),
            onBack = {},
            onEdit = {},
            onDelete = {},
            onBacklinksClick = {},
            onNavigateToNote = {},
            onNavigateToTask = {},
        )
    }
