
package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditor
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditorDefaults
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ButtonSpinner
import com.singularity.todo.core.ui.components.DiscardChangesDialog
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.ImeAwareBackHandler
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.detail.SavedIndicator
import com.singularity.todo.core.ui.detail.rememberSavedPillState
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.rich.EditorToolbar
import com.singularity.todo.core.ui.rich.InternalLinkPickerSheet
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.core.ui.rich.LinkUrlDialog
import com.singularity.todo.core.ui.rich.urlFor
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.feature.nav.NotesRoute
import com.singularity.todo.feature.notes.EditorState
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.presentation.components.NoteAiActionSheet
import com.singularity.todo.feature.notes.presentation.nav.LocalNotesNavigator
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.viewmodel.NoteEditor
import com.singularity.todo.feature.notes.presentation.viewmodel.NoteProposalsIntent
import com.singularity.todo.feature.notes.presentation.viewmodel.NoteProposalsUiEvent
import com.singularity.todo.feature.notes.presentation.viewmodel.NoteProposalsViewModel
import com.singularity.todo.feature.notes.presentation.viewmodel.NotesEditorIntent
import com.singularity.todo.feature.notes.rememberEditorSession
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.presentation.components.ProposalCardsSection
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

// ─── Screen entry ──────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteEditorScreen(
    route: NotesRoute.Editor,
    viewModel: NoteEditor = koinViewModel(),
) {
    val navigator = LocalNotesNavigator.current
    val editorState by viewModel.stateFlow.collectAsStateWithLifecycle()

    LaunchedEffect(route.noteId, route.taskId) {
        when {
            route.noteId != null -> viewModel.onIntent(NotesEditorIntent.OpenNote(route.noteId.value))
            route.taskId != null -> viewModel.createNoteForTask(route.taskId)
            else -> viewModel.onIntent(NotesEditorIntent.CreateNote)
        }
    }

    // Saved-pill animation: one state holder owns the timer (see SavedPillState).
    // The filtered flow is remembered so recomposition does not restart the collector
    // and drop a pulse that lands mid-restart.
    val savedPulses =
        remember(viewModel.events) {
            viewModel.events.filterIsInstance<NotesUiEvent.SavedPulse>()
        }
    val savedPill = rememberSavedPillState(savedPulses)

    // The AI's proposed changes to this note. A note that is being created has none
    // yet, so the ViewModel is asked about an empty id and shows nothing.
    val proposalsViewModel: NoteProposalsViewModel =
        koinViewModel {
            parametersOf(NoteId.fromString(route.noteId?.value.orEmpty()))
        }
    val proposalsState by proposalsViewModel.stateFlow.collectAsStateWithLifecycle()

    // Leaving with text the editor has not stored yet asks first. `isDirty` stands
    // until the text has been written (NoteEditor clears it in onAutosaved and in
    // onSaved), so the guard asks only while a back press would really drop keystrokes.
    var showDiscard by rememberSaveable { mutableStateOf(false) }
    val onBack: () -> Unit = {
        viewModel.onIntent(NotesEditorIntent.Close)
        navigator.back()
    }
    val guardedBack: () -> Unit = {
        if (editorState.draft.isDirty) {
            showDiscard = true
        } else {
            onBack()
        }
    }
    // The system back press means what the header's back button means — and
    // with the keyboard open it means "close the keyboard" first.
    //
    // The screen keeps its own handler, and with it stays outside the platform's
    // predictive back: the back press *asks* ("discard changes?"), and a question
    // has no preview to draw (#3301).
    ImeAwareBackHandler { guardedBack() }
    NoteEditorScreenContent(
        editorState = editorState,
        noteNotFound = viewModel.noteNotFound,
        onTitleChange = { title -> viewModel.onIntent(NotesEditorIntent.EditTitle(title)) },
        onBodyChange = { html -> viewModel.onIntent(NotesEditorIntent.EditBody(html)) },
        onSaveNow = { viewModel.onIntent(NotesEditorIntent.SaveNow) },
        onBack = guardedBack,
        savedVisible = savedPill.visible,
        searchNotesForLink = viewModel::searchNotesForLink,
        searchTasksForLink = viewModel::searchTasksForLink,
        onAiAction = { action -> viewModel.onIntent(NotesEditorIntent.RunAiAction(action)) },
        pendingProposals = proposalsState.proposals,
        onConfirmProposal = { itemId ->
            proposalsViewModel.onIntent(NoteProposalsIntent.Confirm(itemId))
        },
        onRejectProposal = { itemId, reason ->
            proposalsViewModel.onIntent(NoteProposalsIntent.Reject(itemId, reason))
        },
        onConfirmAllProposals = { proposalId ->
            proposalsViewModel.onIntent(NoteProposalsIntent.ConfirmAll(proposalId))
        },
        onDismissProposal = { proposalId ->
            proposalsViewModel.onIntent(NoteProposalsIntent.Dismiss(proposalId))
        },
        onEditProposal = { itemId, text ->
            proposalsViewModel.onIntent(NoteProposalsIntent.Edit(itemId, text))
        },
        proposalFailures = proposalsState.failures,
    )

    // "Discard" leaves and drops the text — the same thing Close has always done —
    // but the user says so first.
    if (showDiscard) {
        DiscardChangesDialog(
            onDiscard = {
                showDiscard = false
                onBack()
            },
            onKeepEditing = { showDiscard = false },
        )
    }

    // The proposals carry their own failures, on their own bus. They are merged into
    // the editor's notification stream rather than hosted separately: two hosts over
    // one editor would show two snackbars in the same place.
    EditorNotifications(
        viewModel = viewModel,
        proposalsViewModel = proposalsViewModel,
        onNavigateBack = { navigator.back() },
    )
}

/**
 * The editor's notifications, with the proposals' own failures merged into the same
 * stream.
 *
 * Two hosts over one editor would show two snackbars in the same place, so the
 * proposals' failures travel in the editor's stream rather than being hosted
 * separately.
 */
@Composable
private fun EditorNotifications(
    viewModel: NoteEditor,
    proposalsViewModel: NoteProposalsViewModel,
    onNavigateBack: () -> Unit,
) {
    val notifications =
        remember(viewModel.events, proposalsViewModel.events) {
            merge(
                viewModel.events.map { it.toNotification() },
                proposalsViewModel.events.map { event ->
                    when (event) {
                        is NoteProposalsUiEvent.ShowError -> Notification.Error(event.message)
                    }
                },
            )
        }

    NotificationHost(
        events = notifications,
        onNavigateBack = onNavigateBack,
        modifier = Modifier.testTag(TestTags.NOTE_EDITOR_NOTIFICATION_HOST),
    )
}

// ─── Content ─────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteEditorScreenContent(
    editorState: DraftUiStateCompat,
    onTitleChange: (title: String) -> Unit,
    onBodyChange: (html: String) -> Unit,
    onSaveNow: () -> Unit,
    onBack: () -> Unit,
    noteNotFound: Boolean = false,
    savedVisible: Boolean = false,
    searchNotesForLink: (suspend (String) -> List<LinkResult>)? = null,
    searchTasksForLink: (suspend (String) -> List<LinkResult>)? = null,
    onAiAction: ((com.singularity.todo.feature.notes.NoteAiAction) -> Unit)? = null,
    pendingProposals: ImmutableList<AiProposal> = persistentListOf(),
    onConfirmProposal: (ProposalItemId) -> Unit = {},
    onRejectProposal: (ProposalItemId, String?) -> Unit = { _, _ -> },
    onConfirmAllProposals: (ProposalId) -> Unit = {},
    onDismissProposal: (ProposalId) -> Unit = {},
    onEditProposal: ((ProposalItemId, String) -> Unit)? = null,
    proposalFailures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
) {
    // One overlay at a time: the AI action sheet and the two link sheets are
    // siblings, so they share a single holder rather than a flag each.
    val overlay = rememberOverlayState<NoteEditorSheet>()

    if (noteNotFound) {
        return EmptyState(title = "Note not found")
    }

    val draft = editorState.draft
    val session = rememberEditorSession(draft) { _, html -> onBodyChange(html) }

    // The field owns the title's text; the draft keeps the domain value. An external
    // title (the AI rewriting it, a sync) comes back through the bridge.
    //
    // The draft hands over the source, and the source says what it is: the editor
    // owns the title, so the draft counts the replacements and the bridge lifts its
    // echo guard for the value that arrives with a new count. Without it the guard
    // treats the rewrite as a lagging upstream and drops it.
    val titleState =
        rememberBridgedTextFieldState(
            source = draft.titleSource,
            onTextChanged = onTitleChange,
        )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Note") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag(TestTags.NOTE_EDITOR_BACK)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    SavedIndicator(
                        visible = savedVisible,
                        modifier = Modifier.testTag(TestTags.NOTE_EDITOR_SAVED_INDICATOR),
                    )
                    IconButton(
                        onClick = {
                            // Flush the editor before the save reads the draft.
                            //
                            // The body lives inside the editor's state object, and the
                            // dispatch to the ViewModel is asynchronous: a save issued in
                            // the same frame as the last keystroke would otherwise persist
                            // the *previous* body — the user typed, pressed save, and the
                            // note came back without the text. The flush is a no-op when
                            // the dispatch has already happened.
                            session.dispatchHtml()
                            onSaveNow()
                        },
                        modifier = Modifier.testTag(TestTags.NOTE_EDITOR_SAVE),
                    ) {
                        // A save in flight shows progress inside the button that
                        // started it, as the task and project editors do.
                        if (editorState.isSaving) {
                            ButtonSpinner()
                        } else {
                            Icon(Icons.Filled.Check, contentDescription = "Save")
                        }
                    }
                },
            )
        },
        bottomBar = {
            // The toolbar is the bottom bar, so the keyboard would cover it and
            // the text could no longer be formatted while typing. The app runs
            // edge to edge, so the inset has to be applied here.
            Column(modifier = Modifier.imePadding()) {
                EditorToolbar(
                    richTextState = session.richTextState,
                    onHtmlChange = { session.dispatchHtml() },
                    onAiClick = { overlay.show(NoteEditorSheet.AiAction) },
                    onLinkClick = { overlay.show(NoteEditorSheet.External) },
                    onInternalLinkClick = { overlay.show(NoteEditorSheet.InternalPicker()) },
                )
            }
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            // The changes the AI proposed for this note, waiting for the user's word.
            ProposalCardsSection(
                proposals = pendingProposals,
                onConfirm = onConfirmProposal,
                onReject = onRejectProposal,
                onConfirmAll = { proposalId -> onConfirmAllProposals(proposalId) },
                onDismiss = { proposalId -> onDismissProposal(proposalId) },
                onEdit = onEditProposal,
                failures = proposalFailures,
            )
            EditorTitleAndBody(
                session = session,
                titleState = titleState,
            )
        }
    }

    if (overlay.sheet == NoteEditorSheet.External) {
        LinkUrlDialog(
            onConfirm = { url ->
                // The link text is the address: there is no selection to speak for it,
                // and the address is what the user typed.
                session.insertLink(url = url, text = url)
                overlay.dismissSheet()
            },
            onDismiss = {
                overlay.dismissSheet()
            },
        )
    }

    val internalPicker = overlay.sheet as? NoteEditorSheet.InternalPicker
    if (internalPicker != null) {
        InternalLinkPickerSheet(
            onSearch = { q ->
                val notes = searchNotesForLink?.invoke(q) ?: emptyList()
                val tasks = searchTasksForLink?.invoke(q) ?: emptyList()
                notes + tasks
            },
            onSelected = { result ->
                // The title is what the link shows. The sheet offers a note or a task
                // by its title, and a title it shows is a title the link can carry.
                session.insertLink(
                    url = result.kind.urlFor(result.id),
                    text = result.title.ifBlank { "(Untitled)" },
                )
            },
            onDismiss = {
                overlay.dismissSheet()
            },
        )
    }

    if (overlay.sheet == NoteEditorSheet.AiAction) {
        NoteAiActionSheet(
            onSelect = { action ->
                onAiAction?.invoke(action)
                overlay.dismissSheet()
            },
            onDismiss = {
                overlay.dismissSheet()
            },
        )
    }
}

/**
 * Compatibility typealias so [NoteEditorScreenContent] can accept either
 * the legacy [EditorState.Editing] (used by previews) or [DraftUiStateCompat]
 * (the actual runtime type from [NoteEditor.editorState]).
 */
typealias DraftUiStateCompat = com.singularity.todo.core.ui.DraftUiState<EditorState.Editing>

// ─── Title + Body ──────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorTitleAndBody(
    session: EditorSession,
    titleState: TextFieldState,
) {
    val richTextState = session.richTextState

    Column(modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            state = titleState,
            placeholder = { Text("Title") },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag(TestTags.NOTE_EDITOR_TITLE_INPUT),
            lineLimits = TextFieldLineLimits.SingleLine,
        )

        RichTextEditor(
            state = richTextState,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp)
                    .testTag(TestTags.NOTE_EDITOR_BODY),
            colors =
                RichTextEditorDefaults.richTextEditorColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                ),
            placeholder = { Text("Start writing...") },
        )
    }
}

// ─── Preview ─────────────────────────────────────────────────────────────────

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NoteEditorScreenEditingPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        NotesPreviewWrapper {
            NoteEditorScreenContent(
                editorState =
                    DraftUiStateCompat(
                        draft =
                            EditorState.Editing(
                                id = "n1",
                                title = Revisioned.initial("Meeting Notes"),
                                html = Revisioned.initial("<p>Discussed <b>Q4 goals</b> with the team.</p>"),
                                isDirty = false,
                            ),
                    ),
                onTitleChange = { },
                onBodyChange = { },
                onSaveNow = {},
                onBack = {},
                // The AI action sheet opens from the toolbar's AI button and is held
                // in the screen's own overlay state, so the preview needs no extra
                // seam to open it — tapping that button in the preview opens it too.
                savedVisible = false,
                onAiAction = null,
            )
        }
    }

@Preview
@Composable
private fun NoteEditorScreenDirtyPreview() =
    PreviewThemed(darkTheme = true, useSurface = false) {
        NotesPreviewWrapper {
            NoteEditorScreenContent(
                editorState =
                    DraftUiStateCompat(
                        draft =
                            EditorState.Editing(
                                id = "n2",
                                title = Revisioned.initial("Draft"),
                                html = Revisioned.initial("<p>Work in progress...</p>"),
                                isDirty = true,
                            ),
                    ),
                onTitleChange = { },
                onBodyChange = { },
                onSaveNow = {},
                onBack = {},
                // The AI action sheet opens from the toolbar's AI button and is held
                // in the screen's own overlay state, so the preview needs no extra
                // seam to open it — tapping that button in the preview opens it too.
                savedVisible = false,
                onAiAction = null,
            )
        }
    }
