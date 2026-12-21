
package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.ProposalItemId
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.ButtonSpinner
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.ImeAwareBackHandler
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.detail.SavedIndicator
import com.singularity.todo.core.ui.detail.SavedPillState
import com.singularity.todo.core.ui.detail.rememberSavedPillState
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.rich.CodeBlockLanguageDialog
import com.singularity.todo.core.ui.rich.EditorHighlight
import com.singularity.todo.core.ui.rich.EditorSession
import com.singularity.todo.core.ui.rich.EditorToolbar
import com.singularity.todo.core.ui.rich.InternalLinkPickerSheet
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.core.ui.rich.LinkUrlDialog
import com.singularity.todo.core.ui.rich.RichTextEditor
import com.singularity.todo.core.ui.rich.urlFor
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.feature.nav.NotesRoute
import com.singularity.todo.feature.notes.EditorState
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.presentation.components.NoteAiActionSheet
import com.singularity.todo.feature.notes.presentation.components.NoteFindBar
import com.singularity.todo.feature.notes.presentation.components.findMatches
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.note_find_button

// ─── Screen entry ──────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NoteEditorScreen(
    route: NotesRoute.Editor,
    viewModel: NoteEditor = koinViewModel(),
) {
    val navigator = LocalNotesNavigator.current
    val editorState by viewModel.stateFlow.collectAsStateWithLifecycle()
    // The editor's input is closed from the close **request** on: the screen waits
    // for the proposals' writes to settle before the editor writes, and a keystroke
    // in that window would be text no store holds — the title's push lands after the
    // closing write settled, and the writer is sealed by then (#2724 review, round 16
    // and round 20).
    val inputClosed by viewModel.isInputClosed.collectAsStateWithLifecycle()

    LaunchedEffect(route.noteId, route.taskId) {
        when {
            route.noteId != null -> viewModel.onIntent(NotesEditorIntent.OpenNote(route.noteId.value))
            route.taskId != null -> viewModel.createNoteForTask(route.taskId)
            else -> viewModel.onIntent(NotesEditorIntent.CreateNote)
        }
    }

    // Saved-pill animation: one state holder owns the timer (see SavedPillState).
    //
    // The holder is driven by the screen's *single* collection of the editor's
    // events, not by a second one of its own: the event bus is a channel, and a
    // channel has one consumer — two collectors split the events between them, and
    // the close that reports "the write succeeded" could be swallowed by the pill's
    // filter, leaving the user in an editor that refuses to close.
    val savedPill = rememberSavedPillState()

    // The AI's proposed changes to this note. A note that is being created has none
    // yet, so the ViewModel is asked about an empty id and shows nothing.
    val proposalsViewModel: NoteProposalsViewModel =
        koinViewModel {
            parametersOf(NoteId.fromString(route.noteId?.value.orEmpty()))
        }
    val proposalsState by proposalsViewModel.stateFlow.collectAsStateWithLifecycle()

    // The editor's session is created here, not in the content: the back gesture
    // has to flush the editor's last keystrokes into the draft before the draft is
    // written, and only the screen entry holds both the session and the ViewModel.
    val session =
        rememberEditorSession(editorState.draft) { html ->
            viewModel.onIntent(NotesEditorIntent.EditBody(html))
        }

    // Leaving the editor writes what the user typed: the editor autosaves, so the
    // text on screen *is* the note, and the back gesture is not a discard. The
    // ViewModel writes the draft and reports back — the screen leaves when the write
    // succeeded, and stays open (with the text still on it) when it did not (#2724).
    //
    // The flush comes first: the body lives inside the editor's state object, and
    // the dispatch to the ViewModel is asynchronous — a back press in the same frame
    // as the last keystroke would otherwise write the *previous* body, exactly the
    // race the Save button already closes with the same call.
    // The title's field pushes its text to the ViewModel asynchronously — the push
    // is observed, so it lands a beat after the keystroke. The close writes the
    // draft, so it has to ask for that push to happen *now*: a back press in the
    // same frame as the last keystroke would otherwise write the title from before
    // that keystroke (#2724). The handle lives here because both back paths (the
    // header's button and the system gesture) flush through it.
    val titleFlush = remember { TextFieldFlush() }

    // The screen's own scope: the close waits for the proposals' writes, and that
    // wait is a coroutine.
    val scope = rememberCoroutineScope()

    val onBack: () -> Unit = {
        titleFlush.flush()
        session.flush()
        // The editor's input closes **with the request**, not with the write: the
        // screen waits for the proposals' writes to settle below, and a keystroke
        // in that window would be text no store holds — the title's push lands
        // after the closing write settled, and the writer is sealed by then, so
        // the text is dropped exactly like the one #2724 is about (#2724 review,
        // round 20, role B).
        viewModel.requestClose()
        // The proposals write the same note row the closing write writes, so the two
        // must not overlap. The card closes with the editor — the way the title
        // field and the formatting bar close — and the write that was already running
        // finishes before the editor writes. The editor's write is then the last one:
        // a change applied after it would put the note back to what the card said,
        // and the text the user just wrote would be gone (#2724 review, round 18).
        proposalsViewModel.freeze()
        scope.launch {
            proposalsViewModel.settle()
            viewModel.onIntent(NotesEditorIntent.Close)
        }
    }
    // The system back press means what the header's back button means — and
    // with the keyboard open it means "close the keyboard" first.
    //
    // The screen keeps its own handler, and with it stays outside the platform's
    // predictive back: the back press *writes* the draft and leaves, and a write
    // has no preview to draw (#3301).
    ImeAwareBackHandler { onBack() }
    NoteEditorScreenContent(
        editorState = editorState,
        session = session,
        titleFlush = titleFlush,
        noteNotFound = viewModel.noteNotFound,
        readOnly = inputClosed,
        onTitleChange = { title -> viewModel.onIntent(NotesEditorIntent.EditTitle(title)) },
        onSaveNow = { viewModel.onIntent(NotesEditorIntent.SaveNow) },
        onBack = onBack,
        savedVisible = savedPill.visible,
        searchNotesForLink = viewModel::searchNotesForLink,
        searchTasksForLink = viewModel::searchTasksForLink,
        onAiAction = { action -> viewModel.onIntent(NotesEditorIntent.RunAiAction(action)) },
        pendingProposals = proposalsState.proposals,
        proposalsEnabled = !inputClosed && !proposalsState.isFrozen,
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

    // The proposals carry their own failures, on their own bus. They are merged into
    // the editor's notification stream rather than hosted separately: two hosts over
    // one editor would show two snackbars in the same place.
    EditorNotifications(
        viewModel = viewModel,
        proposalsViewModel = proposalsViewModel,
        savedPill = savedPill,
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
    savedPill: SavedPillState,
    onNavigateBack: () -> Unit,
) {
    // One collection of the editor's events, and the pill is driven from it: the
    // event bus is a channel, and a second collector would take half the events —
    // including the "the write succeeded, leave" one.
    val notifications =
        remember(viewModel.events, proposalsViewModel.events) {
            merge(
                viewModel.events.map { event ->
                    // The pill is driven from this one collection.
                    if (event is NotesUiEvent.SavedPulse) savedPill.pulse()
                    // The card answers the editor: a close that failed leaves the
                    // editor open, so the card opens with it.
                    proposalsViewModel.onEditorEvent(event)
                    event.toNotification()
                },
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
    session: EditorSession,
    titleFlush: TextFieldFlush,
    onTitleChange: (title: String) -> Unit,
    onSaveNow: () -> Unit,
    onBack: () -> Unit,
    noteNotFound: Boolean = false,
    savedVisible: Boolean = false,
    readOnly: Boolean = false,
    searchNotesForLink: (suspend (String) -> List<LinkResult>)? = null,
    searchTasksForLink: (suspend (String) -> List<LinkResult>)? = null,
    onAiAction: ((com.singularity.todo.feature.notes.NoteAiAction) -> Unit)? = null,
    pendingProposals: ImmutableList<AiProposal> = persistentListOf(),
    proposalsEnabled: Boolean = true,
    onConfirmProposal: (ProposalItemId) -> Unit = {},
    onRejectProposal: (ProposalItemId, String?) -> Unit = { _, _ -> },
    onConfirmAllProposals: (ProposalId) -> Unit = {},
    onDismissProposal: (ProposalId) -> Unit = {},
    onEditProposal: ((ProposalItemId, String) -> Unit)? = null,
    proposalFailures: ImmutableMap<ProposalItemId, String> = persistentMapOf(),
) {
    // One overlay at a time: the AI action sheet and the two link sheets are
    // siblings, so they share a single holder rather than a flag each.
    val overlay = rememberOverlayState<NoteEditorSheet>(codec = NoteEditorSheetCodec)

    // ─── Find in the note ───────────────────────────────────────────────
    //
    // The bar holds the query and the count; the editor holds the matches, drawn
    // over the text. Nothing that happens in the bar changes the note: a search
    // is a way of reading the note, and the note that is read is the note that
    // was written.
    val findQuery: TextFieldState = rememberTextFieldState()
    var findOpen by remember { mutableStateOf(false) }
    var currentMatch by remember { mutableIntStateOf(0) }

    // The text of the note as the editor draws it. It is read through a derived
    // state, so the bar is recomposed when the note changes under it — a match
    // that was found in the old text is not a match in the new one.
    val bodyText by remember(session) { derivedStateOf { session.text } }
    val query = findQuery.text.toString()
    val matches = remember(query, bodyText) { findMatches(bodyText, query) }
    val safeMatch = if (matches.isEmpty()) -1 else currentMatch.coerceIn(0, matches.lastIndex)

    // The matches are drawn over the text. The current match is drawn in the
    // theme's accent and the others in a quieter shade of it, so the one the
    // person is on is the one that stands out.
    val currentMatchColor = MaterialTheme.colorScheme.tertiary
    val otherMatchColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
    LaunchedEffect(matches, safeMatch, findOpen, currentMatchColor, otherMatchColor) {
        if (!findOpen || matches.isEmpty()) {
            session.clearHighlights()
        } else {
            session.setHighlights(
                matches.mapIndexed { index, range ->
                    EditorHighlight(
                        range = range,
                        color = if (index == safeMatch) currentMatchColor else otherMatchColor,
                    )
                },
            )
        }
    }

    if (noteNotFound) {
        return EmptyState(title = "Note not found")
    }

    val draft = editorState.draft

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
            flush = titleFlush,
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
                            findOpen = !findOpen
                            if (!findOpen) {
                                // The matches leave the text with the bar.
                                session.clearHighlights()
                            }
                        },
                        modifier = Modifier.testTag(TestTags.NOTE_EDITOR_FIND),
                    ) {
                        Icon(Icons.Filled.Search, contentDescription = stringResource(Res.string.note_find_button))
                    }
                    IconButton(
                        onClick = {
                            // Flush the editor before the save reads the draft.
                            //
                            // The body lives inside the editor's state object, and the
                            // title inside the title's field, and both reach the
                            // ViewModel asynchronously: a save issued in the same frame
                            // as the last keystroke would otherwise persist the
                            // *previous* text — the user typed, pressed save, and the
                            // note came back without it. The flushes are no-ops when the
                            // dispatches have already happened.
                            titleFlush.flush()
                            session.flush()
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
                    session = session,
                    onLinkClick = { overlay.show(NoteEditorSheet.External) },
                    onInternalLinkClick = { overlay.show(NoteEditorSheet.InternalPicker()) },
                    onCodeBlockClick = { overlay.show(NoteEditorSheet.CodeBlock) },
                    // The AI affordance is the note's, not the toolbar's: the bar
                    // offers a trailing action and the screen says what it is.
                    trailingAction = {
                        IconButton(
                            onClick = { overlay.show(NoteEditorSheet.AiAction) },
                            enabled = !readOnly,
                        ) {
                            Icon(
                                Icons.Filled.AutoAwesome,
                                contentDescription = "AI improve",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    },
                    // The bar edits the content behind the editor's back — it applies
                    // the action to the rich text state and dispatches the result.
                    // While the editor closes, that would change what the editor
                    // shows without changing what the store holds, so the bar is
                    // closed with the rest of the editor's input.
                    enabled = !readOnly,
                )
            }
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            // The changes the AI proposed for this note, waiting for the user's word.
            //
            // The card closes with the editor: it writes the same note row the
            // editor's closing write writes, so a change applied while the editor is
            // on its way out would land after that write and undo it.
            ProposalCardsSection(
                proposals = pendingProposals,
                onConfirm = onConfirmProposal,
                onReject = onRejectProposal,
                onConfirmAll = { proposalId -> onConfirmAllProposals(proposalId) },
                onDismiss = { proposalId -> onDismissProposal(proposalId) },
                onEdit = onEditProposal,
                failures = proposalFailures,
                enabled = proposalsEnabled,
            )
            EditorTitleAndBody(
                session = session,
                titleState = titleState,
                readOnly = readOnly,
                findBar =
                    if (findOpen) {
                        {
                            NoteFindBar(
                                queryState = findQuery,
                                matchCount = matches.size,
                                currentMatch = safeMatch,
                                onPrevious = {
                                    if (matches.isNotEmpty()) {
                                        currentMatch = (safeMatch - 1 + matches.size) % matches.size
                                    }
                                },
                                onNext = {
                                    if (matches.isNotEmpty()) {
                                        currentMatch = (safeMatch + 1) % matches.size
                                    }
                                },
                                onClose = {
                                    findOpen = false
                                    session.clearHighlights()
                                },
                            )
                        }
                    } else {
                        null
                    },
            )
        }
    }

    if (overlay.sheet == NoteEditorSheet.External) {
        LinkUrlDialog(
            onConfirm = { url ->
                // The link text is the address: there is no selection to speak for it,
                // and the address is what the user typed.
                if (!readOnly) {
                    session.insertLink(url = url, text = url)
                }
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
                //
                // A closed editor takes no link: the closing write already settled,
                // and a link inserted now would be text no store holds.
                if (!readOnly) {
                    session.insertLink(
                        url = result.kind.urlFor(result.id),
                        text = result.title.ifBlank { "(Untitled)" },
                    )
                }
            },
            onDismiss = {
                overlay.dismissSheet()
            },
            // The query the person typed is the picker's payload: it is their own
            // text, and it is the only thing the sheet needs to come back as it
            // was. The field owns it while the sheet is open; the overlay keeps
            // the copy the restore path reads, and the sheet that comes back is
            // seeded with it.
            initialQuery = internalPicker.query,
            onQueryChange = { query ->
                if (query != internalPicker.query) {
                    overlay.show(NoteEditorSheet.InternalPicker(query))
                }
            },
        )
    }

    if (overlay.sheet == NoteEditorSheet.AiAction) {
        NoteAiActionSheet(
            onSelect = { action ->
                if (!readOnly) {
                    onAiAction?.invoke(action)
                }
                overlay.dismissSheet()
            },
            onDismiss = {
                overlay.dismissSheet()
            },
        )
    }

    if (overlay.sheet == NoteEditorSheet.CodeBlock) {
        CodeBlockLanguageDialog(
            onSelected = { language ->
                // The language is part of the block, so it is written with it:
                // the block is coloured by it here and wherever the note is read
                // later.
                if (!readOnly) {
                    session.insertCodeBlock(language = language)
                }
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
    readOnly: Boolean = false,
    findBar: (@Composable () -> Unit)? = null,
) {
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
            readOnly = readOnly,
        )

        findBar?.invoke()

        RichTextEditor(
            session = session,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp)
                    .testTag(TestTags.NOTE_EDITOR_BODY),
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
            placeholder = { Text("Start writing...") },
            readOnly = readOnly,
        )
    }
}

// ─── Preview ─────────────────────────────────────────────────────────────────

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NoteEditorScreenEditingPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        val draft =
            EditorState.Editing(
                id = "n1",
                title = Revisioned.initial("Meeting Notes"),
                html = Revisioned.initial("<p>Discussed <b>Q4 goals</b> with the team.</p>"),
                isDirty = false,
            )
        val session = rememberEditorSession(draft) { }
        NotesPreviewWrapper {
            NoteEditorScreenContent(
                editorState = DraftUiStateCompat(draft = draft),
                session = session,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = { },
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
        val draft =
            EditorState.Editing(
                id = "n2",
                title = Revisioned.initial("Draft"),
                html = Revisioned.initial("<p>Work in progress...</p>"),
                isDirty = true,
            )
        val session = rememberEditorSession(draft) { }
        NotesPreviewWrapper {
            NoteEditorScreenContent(
                editorState = DraftUiStateCompat(draft = draft),
                session = session,
                titleFlush = remember { TextFieldFlush() },
                onTitleChange = { },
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
