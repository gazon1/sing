package com.singularity.todo.feature.notes.presentation.screen

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.CollectEvents
import com.singularity.todo.core.ui.components.ContentState
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.StatefulContent
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.platformVerticalScrollbar
import com.singularity.todo.core.ui.components.shareOutcomeMessage
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.rememberAppResourceEnvironment
import com.singularity.todo.core.ui.textfields.rememberBridgedTextFieldState
import com.singularity.todo.core.ui.theme.NoteSwipeColors
import com.singularity.todo.feature.nav.NotesRoute
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteFilter
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NoteSortOrder
import com.singularity.todo.feature.notes.NotesListState
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.NotesUiState
import com.singularity.todo.feature.notes.components.NoteCardContent
import com.singularity.todo.feature.notes.components.NotesActions
import com.singularity.todo.feature.notes.presentation.nav.LocalNotesNavigator
import com.singularity.todo.feature.notes.presentation.nav.NotesNavigator
import com.singularity.todo.feature.notes.presentation.nav.NotesPreviewWrapper
import com.singularity.todo.feature.notes.presentation.viewmodel.NotesListViewModel
import com.singularity.todo.feature.notes.preview.NotePreviewSamples
import com.singularity.todo.feature.notes.searchQuerySource
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.action_create_note
import singularity_todo.shared.generated.resources.empty_no_notes
import singularity_todo.shared.generated.resources.empty_no_notes_subtitle
import singularity_todo.shared.generated.resources.notes_clear_search
import singularity_todo.shared.generated.resources.notes_delete_selected
import singularity_todo.shared.generated.resources.notes_deleted
import singularity_todo.shared.generated.resources.notes_exit_selection
import singularity_todo.shared.generated.resources.notes_filter_all
import singularity_todo.shared.generated.resources.notes_filter_archived
import singularity_todo.shared.generated.resources.notes_filter_pinned
import singularity_todo.shared.generated.resources.notes_quick_add
import singularity_todo.shared.generated.resources.notes_search
import singularity_todo.shared.generated.resources.notes_selected_count
import singularity_todo.shared.generated.resources.notes_sort
import singularity_todo.shared.generated.resources.notes_sort_updated_asc
import singularity_todo.shared.generated.resources.notes_sort_updated_desc
import singularity_todo.shared.generated.resources.notes_title
import singularity_todo.shared.generated.resources.notes_title_asc
import singularity_todo.shared.generated.resources.notes_title_desc
import singularity_todo.shared.generated.resources.notes_undo
import singularity_todo.shared.generated.resources.share_action

// ─── Screen ─────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesListScreen(
    route: NotesRoute.List,
    viewModel: NotesListViewModel = koinViewModel(),
) {
    val navigator = LocalNotesNavigator.current
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()
    val pendingDelete by viewModel.pendingDelete.collectAsStateWithLifecycle()

    val actions =
        remember(viewModel) {
            NotesActions(viewModel::onIntent)
        }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // The undo offer is part of the screen, so it is said in the screen's
    // language. The effect below is not a composable scope, so the words are
    // read through the environment the screen is drawn in.
    val environment = rememberAppResourceEnvironment()

    // Show undo snackbar when a delete is pending.
    LaunchedEffect(pendingDelete) {
        val pd = pendingDelete ?: return@LaunchedEffect
        val result =
            snackbarHostState.showSnackbar(
                message = getString(environment, Res.string.notes_deleted, pd.title),
                actionLabel = getString(environment, Res.string.notes_undo),
                duration = SnackbarDuration.Short,
            )
        if (result == SnackbarResult.ActionPerformed) {
            actions.onUndoDelete(pd.noteId)
        }
    }

    CollectEvents(viewModel.events) { event ->
        when (event) {
            is NotesUiEvent.NavigateToEditor -> {
                navigator.openEditor(event.noteId)
            }

            // The affordance itself is driven by `pendingDelete`; this event carries
            // the same id and title for the same purpose and is not read here.
            is NotesUiEvent.UndoDelete -> { /* handled by LaunchedEffect above */ }

            is NotesUiEvent.Error -> {
                scope.launch { snackbarHostState.showSnackbar(event.message, duration = SnackbarDuration.Short) }
            }

            is NotesUiEvent.ShareFinished -> {
                // The outcome is reported as it is: the platform took the text, and the
                // words say that much — not that a receiving app delivered it, which
                // this process cannot know.
                scope.launch {
                    snackbarHostState.showSnackbar(
                        message = shareOutcomeMessage(environment, event.outcome),
                        duration = SnackbarDuration.Short,
                    )
                }
            }

            // The editor's events: this screen does not show them, and the list
            // says so by naming them rather than by swallowing whatever comes.
            is NotesUiEvent.AiResult,
            is NotesUiEvent.SaveFailed,
            is NotesUiEvent.CloseFailed,
            is NotesUiEvent.NavigateBack,
            is NotesUiEvent.SavedPulse,
            -> {
                Unit
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { paddingValues ->
        NotesScreenContent(
            state = state,
            navigator = navigator,
            onCreateNote = { title -> actions.onCreateNote(title) },
            actions = actions,
            modifier = Modifier.padding(paddingValues),
        )
    }
}

// ─── Content ────────────────────────────────────────────────────────────────

internal fun NotesUiState.toContentState(): ContentState<ImmutableList<Note>> =
    when (this) {
        is NotesUiState.Loading -> {
            ContentState.Loading
        }

        is NotesUiState.Error -> {
            ContentState.Error(AppError.Unknown(message, code = "notes.render.failed"))
        }

        is NotesUiState.Content -> {
            if (list.isEmpty) {
                ContentState.Empty
            } else {
                ContentState.Ready((list.pinned + list.unpinned).toImmutableList())
            }
        }
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesScreenContent(
    state: NotesUiState,
    navigator: NotesNavigator,
    onCreateNote: (title: String) -> Unit,
    modifier: Modifier = Modifier,
    actions: NotesActions = NotesActions.Empty,
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    val listState = (state as? NotesUiState.Content)?.list
    val isSelectionMode = listState?.isSelectionMode == true
    val selectedCount = listState?.selectedIds?.size ?: 0
    // A share is a share of *one* note: with two notes selected there is no single
    // text to hand over, and an action that quietly picked one of them would be a
    // lie about what was shared.
    val sharedNoteId = listState?.selectedIds?.singleOrNull()

    Scaffold(
        modifier = modifier,
        topBar = {
            Column {
                if (isSelectionMode) {
                    // Selection mode: count + exit + delete
                    TopAppBar(
                        title = { Text(stringResource(Res.string.notes_selected_count, selectedCount)) },
                        selectionTitle = stringResource(Res.string.notes_selected_count, selectedCount),
                        onExitSelection = { actions.onExitSelection() },
                        navigationIcon = {
                            IconButton(onClick = { actions.onExitSelection() }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = stringResource(Res.string.notes_exit_selection),
                                )
                            }
                        },
                        actions = {
                            if (sharedNoteId != null) {
                                IconButton(
                                    onClick = { actions.onShare(sharedNoteId) },
                                    modifier = Modifier.testTag(TestTags.NOTES_SHARE_BUTTON),
                                ) {
                                    Icon(
                                        Icons.Filled.Share,
                                        contentDescription = stringResource(Res.string.share_action),
                                    )
                                }
                            }
                            IconButton(
                                onClick = { actions.onDeleteSelected() },
                                modifier = Modifier.testTag(TestTags.NOTES_DELETE_SELECTED_BUTTON),
                            ) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = stringResource(Res.string.notes_delete_selected),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        },
                        colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                    )
                } else {
                    TopAppBar(
                        title = { Text(stringResource(Res.string.notes_title)) },
                        actions = {
                            Box {
                                IconButton(onClick = { sortMenuExpanded = true }) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Sort,
                                        contentDescription = stringResource(Res.string.notes_sort),
                                    )
                                }
                                SortDropdownMenu(
                                    expanded = sortMenuExpanded,
                                    currentOrder = state.sortOrder,
                                    onSelect = {
                                        actions.onSetSortOrder(it)
                                        sortMenuExpanded = false
                                    },
                                    onDismiss = { sortMenuExpanded = false },
                                )
                            }
                        },
                        colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                            ),
                    )
                    FilterChipRow(
                        currentFilter = state.filter,
                        onFilterChange = { actions.onSetFilter(it) },
                    )
                    NoteSearchField(
                        querySource = state.searchQuerySource,
                        onQueryChange = { actions.onSearchQueryChange(it) },
                    )
                    QuickAddRow(onSubmit = onCreateNote)
                }
                HorizontalDivider()
            }
        },
    ) { padding ->
        RefreshableContent {
            if (state is NotesUiState.Content && state.list.isEmpty) {
                EmptyState(
                    title = stringResource(Res.string.empty_no_notes),
                    subtitle = stringResource(Res.string.empty_no_notes_subtitle),
                    icon = Icons.Filled.Description,
                    testTag = TestTags.NOTES_LIST_EMPTY,
                    modifier = Modifier.padding(padding),
                    actions = {
                        FilledTonalButton(onClick = { onCreateNote("") }) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(Res.string.action_create_note))
                        }
                    },
                )
            } else {
                StatefulContent(
                    state = state.toContentState(),
                    emptyTitle = stringResource(Res.string.empty_no_notes),
                    emptyTestTag = TestTags.NOTES_LIST_EMPTY,
                    onRetry = { actions.onRetry() },
                    modifier = Modifier.padding(padding),
                ) { _, contentModifier ->
                    NoteList(
                        pinned = listState?.pinned ?: persistentListOf(),
                        unpinned = listState?.unpinned ?: persistentListOf(),
                        templates = listState?.templates ?: persistentListOf(),
                        dailyNotes = listState?.dailyNotes ?: persistentListOf(),
                        isSelectionMode = isSelectionMode,
                        selectedIds = listState?.selectedIds ?: persistentSetOf(),
                        navigator = navigator,
                        actions = actions,
                        currentFilter = state.filter,
                        modifier = contentModifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterChipRow(
    currentFilter: NoteFilter,
    onFilterChange: (NoteFilter) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NoteFilter.entries.forEach { filter ->
            FilterChip(
                selected = currentFilter == filter,
                onClick = { onFilterChange(filter) },
                label = { Text(filter.label()) },
                colors =
                    FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                modifier = Modifier.testTag(TestTags.noteFilterChip(filter.name)),
            )
        }
    }
}

/** The filter's name, in the app's words. The filter itself is data; the name is not. */
@Composable
private fun NoteFilter.label(): String =
    when (this) {
        NoteFilter.All -> stringResource(Res.string.notes_filter_all)
        NoteFilter.Pinned -> stringResource(Res.string.notes_filter_pinned)
        NoteFilter.Archived -> stringResource(Res.string.notes_filter_archived)
    }

@Composable
private fun SortDropdownMenu(
    expanded: Boolean,
    currentOrder: NoteSortOrder,
    onSelect: (NoteSortOrder) -> Unit,
    onDismiss: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        // Renders in its own popup window — mapTestTagsAsResourceIds required
        // so Maestro id: selectors can find items inside the menu.
        modifier = Modifier.mapTestTagsAsResourceIds(),
    ) {
        NoteSortOrder.entries.forEach { order ->
            DropdownMenuItem(
                text = { Text(order.label()) },
                onClick = { onSelect(order) },
                leadingIcon =
                    if (currentOrder == order) {
                        { Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null) }
                    } else {
                        null
                    },
            )
        }
    }
}

// ─── Quick-add row ─────────────────────────────────────────────────────────---

// ─── Search field ───────────────────────────────────────────────────────────

/**
 * Title search box.
 *
 * The field owns the text and pushes it to the ViewModel, which keeps the query the list is
 * actually filtered by debounced 200 ms — so a fast typist triggers one repository query
 * rather than one per keystroke.
 */
@Composable
private fun NoteSearchField(
    querySource: StaticText,
    onQueryChange: (String) -> Unit,
) {
    val queryState =
        rememberBridgedTextFieldState(
            source = querySource,
            onTextChanged = onQueryChange,
        )
    OutlinedTextField(
        state = queryState,
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .testTag(TestTags.NOTES_SEARCH_INPUT),
        placeholder = { Text(stringResource(Res.string.notes_search)) },
        lineLimits = TextFieldLineLimits.SingleLine,
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (queryState.text.isNotEmpty()) {
                IconButton(onClick = { queryState.clearText() }) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(Res.string.notes_clear_search))
                }
            }
        },
    )
}

@Composable
private fun QuickAddRow(onSubmit: (String) -> Unit) {
    val textState = rememberTextFieldState()
    val focusManager = LocalFocusManager.current

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            state = textState,
            placeholder = { Text(stringResource(Res.string.notes_quick_add)) },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag(TestTags.NOTES_QUICK_ADD_INPUT),
            lineLimits = TextFieldLineLimits.SingleLine,
            leadingIcon = {
                Icon(Icons.Default.Add, contentDescription = null)
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = {
                val text = textState.text.toString()
                if (text.isNotBlank()) {
                    onSubmit(text.trim())
                    textState.clearText()
                    focusManager.clearFocus()
                }
            },
        )
    }
}

/** The order's name, in the app's words. The order itself is data; the name is not. */
@Composable
private fun NoteSortOrder.label(): String =
    when (this) {
        NoteSortOrder.UpdatedDesc -> stringResource(Res.string.notes_sort_updated_desc)
        NoteSortOrder.UpdatedAsc -> stringResource(Res.string.notes_sort_updated_asc)
        NoteSortOrder.TitleAsc -> stringResource(Res.string.notes_title_asc)
        NoteSortOrder.TitleDesc -> stringResource(Res.string.notes_title_desc)
    }

// ─── List ───────────────────────────────────────────────────────────────────

@Composable
private fun NoteList(
    pinned: ImmutableList<Note>,
    unpinned: ImmutableList<Note>,
    templates: ImmutableList<Note>,
    dailyNotes: ImmutableList<Note>,
    isSelectionMode: Boolean,
    selectedIds: ImmutableSet<NoteId>,
    navigator: NotesNavigator,
    actions: NotesActions,
    currentFilter: NoteFilter,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LazyColumn(
        state = listState,
        modifier =
            modifier
                // The list's tag and the desktop bar share this node: the bar
                // publishes a semantics key, not a second `testTag`, so neither
                // value replaces the other.
                .testTag(TestTags.NOTES_LIST)
                .platformVerticalScrollbar(listState)
                // The cap sits inside the bar, so the bar takes its geometry from
                // the capped column and hugs it on a wide window.
                .widthIn(max = 640.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Daily notes section (shown first, above all other notes)
        if (dailyNotes.isNotEmpty()) {
            stickyHeader(key = "daily_header") {
                Text(
                    text = "Daily Notes",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            items(dailyNotes, key = { "daily_${it.id.value}" }) { note ->
                SwipeableNoteCard(
                    note = note,
                    isSelected = note.id in selectedIds,
                    isSelectionMode = isSelectionMode,
                    navigator = navigator,
                    onLongClick = { actions.onEnterSelection(note.id) },
                    onDelete = { actions.onDelete(note.id) },
                    onTogglePin = { actions.onTogglePin(note.id) },
                    onToggleSelection = { actions.onToggleSelection(note.id) },
                    isArchived = false,
                )
            }
        }

        // Templates section
        if (templates.isNotEmpty()) {
            stickyHeader(key = "templates_header") {
                Text(
                    text = "Templates",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            items(templates, key = { "template_${it.id.value}" }) { note ->
                SwipeableNoteCard(
                    note = note,
                    isSelected = note.id in selectedIds,
                    isSelectionMode = isSelectionMode,
                    navigator = navigator,
                    onLongClick = { actions.onEnterSelection(note.id) },
                    onDelete = { actions.onDelete(note.id) },
                    onTogglePin = { actions.onTogglePin(note.id) },
                    onToggleSelection = { actions.onToggleSelection(note.id) },
                    isArchived = false,
                )
            }
        }

        // Pinned section header
        if (pinned.isNotEmpty()) {
            stickyHeader(key = "pinned_header") {
                Text(
                    text = "Pinned",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            items(pinned, key = { "pinned_${it.id.value}" }) { note ->
                SwipeableNoteCard(
                    note = note,
                    isSelected = note.id in selectedIds,
                    isSelectionMode = isSelectionMode,
                    navigator = navigator,
                    onLongClick = { actions.onEnterSelection(note.id) },
                    onDelete = { actions.onDelete(note.id) },
                    onTogglePin = { actions.onTogglePin(note.id) },
                    onToggleSelection = { actions.onToggleSelection(note.id) },
                    isArchived = currentFilter == NoteFilter.Archived,
                    onUnarchive = { actions.onUnarchive(note.id) },
                )
            }
        }

        // Unpinned section header
        if (unpinned.isNotEmpty()) {
            stickyHeader(key = "unpinned_header") {
                Text(
                    text = stringResource(Res.string.notes_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }
        items(unpinned, key = { it.id.value }) { note ->
            SwipeableNoteCard(
                note = note,
                isSelected = note.id in selectedIds,
                isSelectionMode = isSelectionMode,
                navigator = navigator,
                onLongClick = { actions.onEnterSelection(note.id) },
                onDelete = { actions.onDelete(note.id) },
                onTogglePin = { actions.onTogglePin(note.id) },
                onToggleSelection = { actions.onToggleSelection(note.id) },
                isArchived = currentFilter == NoteFilter.Archived,
                onUnarchive = { actions.onUnarchive(note.id) },
            )
        }
    }
}

// ─── Swipeable Card ─────────────────────────────────────────────────────────

/**
 * What a swipe in one direction does to a note.
 *
 * [None] is a real answer: a direction that performs nothing performs nothing,
 * and the background says so by showing nothing.
 */
internal enum class NoteSwipeAction {
    None,
    Pin,
    Unarchive,
    Delete,
}

/**
 * The action a swipe in [direction] performs on a note.
 *
 * One table, and both the handler and the background read it. The background
 * used to paint the archive colour for every swipe to the right while the
 * gesture pinned the note, so the colour named an action the swipe did not do,
 * and an archived note — whose swipe to the right does nothing at all — got
 * the same archive colour and no icon.
 */
internal fun noteSwipeAction(
    direction: SwipeToDismissBoxValue,
    isArchived: Boolean,
): NoteSwipeAction =
    when (direction) {
        SwipeToDismissBoxValue.StartToEnd -> if (isArchived) NoteSwipeAction.None else NoteSwipeAction.Pin
        SwipeToDismissBoxValue.EndToStart -> if (isArchived) NoteSwipeAction.Unarchive else NoteSwipeAction.Delete
        SwipeToDismissBoxValue.Settled -> NoteSwipeAction.None
    }

/**
 * What the background of a swipe looks like: the colour and the icon of the
 * action that is about to run.
 */
internal data class NoteSwipeLook(val color: Color, val icon: ImageVector?)

/** The colour and the icon that name [action]. */
internal fun noteSwipeLook(action: NoteSwipeAction): NoteSwipeLook =
    when (action) {
        NoteSwipeAction.Pin -> NoteSwipeLook(NoteSwipeColors.Pin, Icons.Default.PushPin)
        NoteSwipeAction.Unarchive -> NoteSwipeLook(NoteSwipeColors.UnArchive, Icons.Filled.Autorenew)
        NoteSwipeAction.Delete -> NoteSwipeLook(NoteSwipeColors.Delete, Icons.Default.Delete)
        NoteSwipeAction.None -> NoteSwipeLook(Color.Transparent, null)
    }

/**
 * Runs the action a swipe performs.
 *
 * The handler, as a function the gesture's effect and the background's colour
 * can be read against: a test can ask which of the three actions a direction
 * runs, without a screen and without a gesture.
 */
internal fun performNoteSwipe(
    action: NoteSwipeAction,
    onTogglePin: () -> Unit,
    onUnarchive: () -> Unit,
    onDelete: () -> Unit,
) {
    when (action) {
        NoteSwipeAction.Pin -> {
            onTogglePin()
        }

        NoteSwipeAction.Unarchive -> {
            onUnarchive()
        }

        NoteSwipeAction.Delete -> {
            onDelete()
        }

        NoteSwipeAction.None -> {}
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SwipeableNoteCard(
    note: Note,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    navigator: NotesNavigator,
    onLongClick: () -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleSelection: () -> Unit,
    isArchived: Boolean = false,
    onUnarchive: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val dismissState = rememberSwipeToDismissBoxState()

    LaunchedEffect(dismissState.currentValue) {
        performNoteSwipe(
            action = noteSwipeAction(dismissState.currentValue, isArchived),
            onTogglePin = onTogglePin,
            onUnarchive = onUnarchive,
            onDelete = onDelete,
        )
    }

    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd =
            !isSelectionMode &&
                noteSwipeAction(SwipeToDismissBoxValue.StartToEnd, isArchived) != NoteSwipeAction.None,
        enableDismissFromEndToStart =
            !isSelectionMode &&
                noteSwipeAction(SwipeToDismissBoxValue.EndToStart, isArchived) != NoteSwipeAction.None,
        backgroundContent = {
            SwipeBackground(dismissState.currentValue, isArchived)
        },
        modifier =
            modifier
                .fillMaxWidth()
                // The title-based tag goes on this node, the outermost one of the item, and
                // not on the card: a Material3 Card is a Surface, and a Surface merges its
                // descendants — a tag below it exists in the unmerged tree only, where no
                // end-to-end test can address it. The id-based tag is on the card itself,
                // which is the merged node and keeps it.
                //
                // `Modifier.testTag` stores a single value, so one node cannot carry both
                // tags; the outer node and the card are two nodes.
                .testTag(TestTags.noteItemByTitle(note.title)),
    ) {
        NoteCardContent(
            note = note,
            isSelected = isSelected,
            modifier =
                Modifier.combinedClickable(
                    role = Role.Button,
                    onClick = {
                        if (isSelectionMode) {
                            onToggleSelection()
                        } else {
                            navigator.openPreview(note.id)
                        }
                    },
                    onLongClick = onLongClick,
                ),
        )
    }
}

@Composable
private fun SwipeBackground(
    dismissValue: SwipeToDismissBoxValue,
    isArchived: Boolean,
) {
    val look = noteSwipeLook(noteSwipeAction(dismissValue, isArchived))
    val color by animateColorAsState(
        targetValue = look.color,
        label = "swipe_bg",
    )
    val alignment =
        when (dismissValue) {
            SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
            SwipeToDismissBoxValue.EndToStart -> Alignment.CenterEnd
            SwipeToDismissBoxValue.Settled -> Alignment.Center
        }
    val icon = look.icon

    Box(
        Modifier
            .fillMaxSize()
            .background(color)
            .padding(horizontal = 20.dp),
        contentAlignment = alignment,
    ) {
        icon?.let {
            Icon(
                imageVector = it,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

// ─── Preview ────────────────────────────────────────────────────────────────

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NotesScreenContentPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        NotesPreviewWrapper {
            NotesScreenContent(
                state =
                    NotesUiState.Content(
                        list =
                            NotesListState(
                                pinned =
                                    persistentListOf(
                                        NotePreviewSamples.note("n1", "Pinned Note", "**Pinned** content"),
                                    ),
                                unpinned =
                                    persistentListOf(
                                        NotePreviewSamples.note("n2", "Ideas", "Meeting notes and **brainstorming**"),
                                        NotePreviewSamples.note("n3", "Shopping list"),
                                    ),
                            ),
                        filter = NoteFilter.All,
                        sortOrder = NoteSortOrder.UpdatedDesc,
                        searchQuery = FieldOwnedText.empty(),
                    ),
                navigator = LocalNotesNavigator.current,
                onCreateNote = { NoteId.fromString("preview-note-id") },
                actions = NotesActions.Empty,
            )
        }
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun NotesScreenEmptyPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        NotesPreviewWrapper {
            NotesScreenContent(
                state =
                    NotesUiState.Content(
                        list = NotesListState(),
                        filter = NoteFilter.All,
                        sortOrder = NoteSortOrder.UpdatedDesc,
                        searchQuery = FieldOwnedText.empty(),
                    ),
                navigator = LocalNotesNavigator.current,
                onCreateNote = { NoteId.fromString("preview-note-id") },
                actions = NotesActions.Empty,
            )
        }
    }
