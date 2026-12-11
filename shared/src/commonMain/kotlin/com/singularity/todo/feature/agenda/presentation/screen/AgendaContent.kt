package com.singularity.todo.feature.agenda.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.CallMerge
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.LocalFabBottomSpace
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.components.platformVerticalScrollbar
import com.singularity.todo.core.ui.mapTestTagsAsResourceIds
import com.singularity.todo.core.ui.menu.onSecondaryClick
import com.singularity.todo.core.ui.onboarding.SpotlightAnchorId
import com.singularity.todo.core.ui.onboarding.SpotlightAnchorRegistry
import com.singularity.todo.core.ui.onboarding.spotlightAnchor
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.model.AgendaIntent
import com.singularity.todo.feature.agenda.domain.model.AgendaRowItem
import com.singularity.todo.feature.agenda.domain.model.DateGrouping
import com.singularity.todo.feature.agenda.domain.model.RenderedSection
import com.singularity.todo.feature.agenda.presentation.state.AgendaUiState
import com.singularity.todo.feature.agenda.presentation.state.toTaskUi
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskMarking
import com.singularity.todo.feature.tasks.presentation.components.list.SwipeableTaskRow
import com.singularity.todo.feature.tasks.presentation.components.list.TaskRowFlat
import com.singularity.todo.feature.tasks.presentation.model.TaskUi
import com.singularity.todo.preview.PreviewSamples
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.agenda_more_actions
import singularity_todo.shared.generated.resources.agenda_multi_date
import singularity_todo.shared.generated.resources.agenda_save_current
import singularity_todo.shared.generated.resources.agenda_saved_views
import singularity_todo.shared.generated.resources.agenda_smart_lists

/**
 * Content composable for the Agenda screen.
 *
 * Stateless — receives [AgendaUiState] and emits [AgendaIntent] via [onIntent].
 * Used by [AgendaScreen] (production) and preview.
 *
 * The [contextMenuHost] slot renders the task context menu — the JVM popup for
 * right-click, an Android bottom sheet for long-press. Both are provided by the
 * platform-specific [AgendaNavGraph][com.singularity.todo.feature.agenda.presentation.nav.AgendaNavGraph]
 * implementations; the default is a no-op (previews).
 *
 * @param state The current agenda UI state.
 * @param title Title to display in the top app bar.
 * @param onIntent Called when the user performs an action.
 * @param onMultiDateCreate Called when the user taps the "task on several days"
 *   action. The screen opens the date picker; the content only offers the entry
 *   point, so the picker is not a preview that lies about being usable. The action
 *   lives in the top bar's overflow menu, not on the bar itself.
 * @param onSavedViewsClick Called when the user taps the saved views action.
 * @param onSaveCurrentClick Called when the user taps the save-current-agenda action.
 *   It lives in the top bar's overflow menu, not on the bar itself.
 * @param onBack When non-null, the top bar draws a back arrow for a screen that owns
 *   the way out of the agenda graph.
 * @param overrideShell Whether this bar publishes its title and back arrow to the shell.
 * @param contextMenuHost Slot for the task context menu renderer.
 * @param modifier Compose modifier.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgendaContent(
    state: AgendaUiState,
    title: String,
    greeting: String = "",
    onIntent: (AgendaIntent) -> Unit,
    onSavedViewsClick: (() -> Unit)? = null,
    onSmartListsClick: (() -> Unit)? = null,
    onMultiDateCreate: (() -> Unit)? = null,
    onSaveCurrentClick: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    overrideShell: Boolean = false,
    spotlightRegistry: SpotlightAnchorRegistry? = null,
    contextMenuHost: @Composable (
        taskUi: TaskUi,
        offset: DpOffset,
        onDismiss: () -> Unit,
        onIntent: (AgendaIntent) -> Unit,
    ) -> Unit = {
        _,
        _,
        _,
        _,
        ->
    },
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    // Routing state: which task is right-clicked and where.
    // Managed here in the screen layer per ui-event-vs-state skill.
    var contextMenuTask by remember { mutableStateOf<TaskUi?>(null) }
    var contextMenuOffset by remember { mutableStateOf<DpOffset?>(null) }

    fun openContextMenu(
        taskUi: TaskUi,
        offset: DpOffset,
    ) {
        contextMenuTask = taskUi
        contextMenuOffset = offset
    }

    fun dismissContextMenu() {
        contextMenuTask = null
        contextMenuOffset = null
    }

    val isSelectionMode = state is AgendaUiState.Loaded && state.isSelectionMode
    val selectedTaskIds = (state as? AgendaUiState.Loaded)?.selectedTaskIds ?: persistentSetOf()
    val selectedCount = selectedTaskIds.size
    // Merging is offered when the selection spans exactly two series: one series
    // is already one piece of work, and three is a question this action does not
    // answer.
    val selectedSeriesIds =
        (state as? AgendaUiState.Loaded)
            ?.sections
            ?.flatMap { it.tasks }
            ?.filter { it.task.id in selectedTaskIds }
            ?.mapNotNull { it.task.seriesId }
            ?.distinct()
            .orEmpty()
    val canMergeSeries = selectedSeriesIds.size == 2

    Scaffold(
        topBar = {
            Column {
                if (isSelectionMode) {
                    // Selection mode: count + exit + delete
                    TopAppBar(
                        title = { Text("$selectedCount selected") },
                        selectionTitle = "$selectedCount selected",
                        onExitSelection = { onIntent(AgendaIntent.ExitSelectionMode) },
                        overrideShell = overrideShell,
                        navigationIcon = {
                            IconButton(onClick = { onIntent(AgendaIntent.ExitSelectionMode) }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Exit selection",
                                )
                            }
                        },
                        actions = {
                            if (canMergeSeries) {
                                IconButton(
                                    onClick = { onIntent(AgendaIntent.MergeSelectedSeries) },
                                    modifier = Modifier.testTag(TestTags.AGENDA_MERGE_SERIES_BUTTON),
                                ) {
                                    Icon(
                                        Icons.Outlined.CallMerge,
                                        contentDescription = "Merge series",
                                    )
                                }
                            }
                            IconButton(onClick = { onIntent(AgendaIntent.DeleteSelected) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete selected",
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
                        title = { Text(title) },
                        overrideShell = overrideShell,
                        navigationIcon =
                            onBack?.let { back ->
                                {
                                    IconButton(
                                        onClick = back,
                                        modifier = Modifier.testTag(TestTags.TOP_BAR_BACK_BUTTON),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = "Back",
                                        )
                                    }
                                }
                            },
                        actions = {
                            // Saved views stay directly visible: they are the action
                            // people reach for, and the onboarding tour points at this
                            // button. The other two live in the overflow, where a label
                            // can say what they are — three unlabelled icons in a row
                            // told the user nothing about any of them.
                            if (onSavedViewsClick != null) {
                                IconButton(
                                    onClick = onSavedViewsClick,
                                    modifier =
                                        Modifier
                                            .testTag(TestTags.AGENDA_SAVED_VIEWS_BUTTON)
                                            .spotlightAnchorIfRegistered(
                                                SpotlightAnchorId.SavedViews,
                                                spotlightRegistry,
                                            ),
                                ) {
                                    Icon(
                                        AgendaTopBarIcons.savedViews,
                                        contentDescription = stringResource(Res.string.agenda_saved_views),
                                    )
                                }
                            }
                            if (onMultiDateCreate != null ||
                                onSaveCurrentClick != null ||
                                onSmartListsClick != null
                            ) {
                                AgendaOverflowMenu(
                                    onSmartListsClick = onSmartListsClick,
                                    onMultiDateCreate = onMultiDateCreate,
                                    onSaveCurrentClick = onSaveCurrentClick,
                                    spotlightRegistry = spotlightRegistry,
                                )
                            }
                        },
                        colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                            ),
                    )
                }
            }
        },
        modifier = modifier,
    ) { paddingValues ->
        RefreshableContent {
            when (state) {
                is AgendaUiState.Loading -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(paddingValues),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                is AgendaUiState.Error -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(paddingValues),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = state.message,
                                color = MaterialTheme.colorScheme.error,
                            )
                            Button(onClick = { onIntent(AgendaIntent.Retry) }) {
                                Text("Retry")
                            }
                        }
                    }
                }

                is AgendaUiState.Loaded -> {
                    AgendaLoadedBody(
                        state = state,
                        greeting = greeting,
                        isSelectionMode = isSelectionMode,
                        selectedTaskIds = selectedTaskIds,
                        onIntent = onIntent,
                        onOpenContextMenu = ::openContextMenu,
                        listState = listState,
                        modifier = Modifier.padding(paddingValues),
                    )
                }
            }
        }
    }

    // Render the task context menu — JVM popup (right-click) or Android sheet (long-press).
    // Do NOT show context menu while in selection mode.
    val task = contextMenuTask
    val offset = contextMenuOffset
    if (task != null && offset != null && !isSelectionMode) {
        contextMenuHost(task, offset, ::dismissContextMenu, onIntent)
    }
}

/**
 * The loaded agenda body: the greeting, the grouping control when the agenda
 * has a date-grouped section, and the list or its empty state.
 *
 * Its own composable so [AgendaContent] keeps its top-bar and selection branches
 * under the complexity budget: the body is a whole screen region and reads better
 * with a name.
 */
@Composable
private fun AgendaLoadedBody(
    state: AgendaUiState.Loaded,
    greeting: String,
    isSelectionMode: Boolean,
    selectedTaskIds: ImmutableSet<TaskId>,
    onIntent: (AgendaIntent) -> Unit,
    onOpenContextMenu: (TaskUi, DpOffset) -> Unit,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        if (!isSelectionMode && greeting.isNotEmpty()) {
            Text(
                text = greeting,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag(TestTags.AGENDA_GREETING),
            )
        }
        val grouping = state.dateGrouping
        if (!isSelectionMode && grouping != null) {
            AgendaGroupingControl(grouping = grouping, onIntent = onIntent)
        }
        Box(modifier = Modifier.weight(1f)) {
            if (state.sections.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize()) {
                    EmptyState(
                        title = "No tasks",
                        subtitle = "You're all caught up — nothing due in this agenda",
                    )
                }
            } else {
                AgendaList(
                    sections = state.sections,
                    isSelectionMode = isSelectionMode,
                    selectedTaskIds = selectedTaskIds,
                    collapsedSectionIds = state.collapsedSectionIds,
                    onIntent = onIntent,
                    onOpenContextMenu = onOpenContextMenu,
                    listState = listState,
                    isTodayAgenda = state.isTodayAgenda,
                    modifier = Modifier,
                )
            }
        }
    }
}

/**
 * The day / week / month switch for the future feed.
 *
 * The chosen value names the grouping in effect and is stored per profile; the
 * feed re-evaluates when it changes. The same group of tasks is visible under
 * every choice — only the headers change.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgendaGroupingControl(
    grouping: DateGrouping,
    onIntent: (AgendaIntent) -> Unit,
) {
    val options =
        listOf(
            DateGrouping.Day to "Day",
            DateGrouping.Week to "Week",
            DateGrouping.Month to "Month",
        )
    SingleChoiceSegmentedButtonRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        options.forEachIndexed { index, (value, label) ->
            SegmentedButton(
                selected = grouping == value,
                onClick = { onIntent(AgendaIntent.SetDateGrouping(value)) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                modifier =
                    Modifier.testTag(
                        when (value) {
                            DateGrouping.Day -> TestTags.AGENDA_GROUPING_DAY
                            DateGrouping.Week -> TestTags.AGENDA_GROUPING_WEEK
                            DateGrouping.Month -> TestTags.AGENDA_GROUPING_MONTH
                        },
                    ),
            ) {
                Text(label)
            }
        }
    }
}

/**
 * The agenda bar's overflow trigger and the menu it opens.
 *
 * The bar keeps one action visible — saved views — and the infrequent ones live
 * here, behind a menu that can *name* them. A row without a label says nothing
 * about what it does.
 *
 * The menu owns itself inside the published actions block: on Android the shell
 * owns the only bar, so a menu drawn outside that block would be anchored to a
 * composable the shell never renders (see `TaskDetailTopBar`'s KDoc).
 */
@Composable
private fun AgendaOverflowMenu(
    onSmartListsClick: (() -> Unit)?,
    onMultiDateCreate: (() -> Unit)?,
    onSaveCurrentClick: (() -> Unit)?,
    spotlightRegistry: SpotlightAnchorRegistry?,
) {
    // Whether the menu is open. Local UI state: the menu is a gesture, not
    // something the ViewModel or the domain has an opinion about.
    var overflowOpen by remember { mutableStateOf(false) }

    Box {
        IconButton(
            onClick = { overflowOpen = true },
            modifier =
                Modifier
                    .testTag(TestTags.AGENDA_OVERFLOW_BUTTON)
                    .spotlightAnchorIfRegistered(
                        SpotlightAnchorId.AgendaOverflow,
                        spotlightRegistry,
                    ),
        ) {
            Icon(
                Icons.Filled.MoreVert,
                // Not `Res.string.menu`: the desktop shell's drawer button
                // already reads "Menu", and two buttons with the same
                // description make every "the Menu button" selector ambiguous.
                contentDescription = stringResource(Res.string.agenda_more_actions),
            )
        }
        DropdownMenu(
            expanded = overflowOpen,
            onDismissRequest = { overflowOpen = false },
            // Renders in its own popup window — mapTestTagsAsResourceIds
            // required so Maestro id: selectors can find the items inside.
            modifier = Modifier.mapTestTagsAsResourceIds(),
        ) {
            if (onSmartListsClick != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.agenda_smart_lists)) },
                    leadingIcon = {
                        Icon(
                            AgendaTopBarIcons.smartLists,
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        overflowOpen = false
                        onSmartListsClick()
                    },
                    modifier = Modifier.testTag(TestTags.AGENDA_SMART_LISTS_BUTTON),
                )
            }
            if (onMultiDateCreate != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.agenda_multi_date)) },
                    leadingIcon = {
                        Icon(
                            AgendaTopBarIcons.multiDate,
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        overflowOpen = false
                        onMultiDateCreate()
                    },
                    modifier = Modifier.testTag(TestTags.AGENDA_MULTI_DATE_BUTTON),
                )
            }
            if (onSaveCurrentClick != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.agenda_save_current)) },
                    leadingIcon = {
                        Icon(
                            AgendaTopBarIcons.saveCurrent,
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        overflowOpen = false
                        onSaveCurrentClick()
                    },
                    modifier = Modifier.testTag(TestTags.AGENDA_SAVE_CURRENT_BUTTON),
                )
            }
        }
    }
}

@Composable
private fun AgendaList(
    sections: ImmutableList<RenderedSection>,
    isSelectionMode: Boolean,
    selectedTaskIds: ImmutableSet<TaskId>,
    collapsedSectionIds: ImmutableSet<String>,
    onIntent: (AgendaIntent) -> Unit,
    onOpenContextMenu: (TaskUi, DpOffset) -> Unit,
    listState: LazyListState,
    isTodayAgenda: Boolean,
    modifier: Modifier = Modifier,
) {
    // The shell's floating action button floats over the list, and Material3's
    // Scaffold keeps no room for it. The shell publishes the space the button
    // takes, and the list keeps its last row clear of it (#2743). The space is
    // zero when no button is on screen, so nothing is reserved for one.
    val fabBottomSpace = LocalFabBottomSpace.current
    LazyColumn(
        state = listState,
        modifier =
            modifier
                .fillMaxSize()
                .platformVerticalScrollbar(listState)
                .widthIn(max = 640.dp),
        contentPadding = PaddingValues(top = 8.dp, bottom = 8.dp + fabBottomSpace),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for (section in sections) {
            val isOverdueSection = section.id == AgendaPresets.OVERDUE_SECTION_ID
            val collapsed = section.id in collapsedSectionIds
            val overdueCount = section.badge ?: section.tasks.size
            // Keep the controls on a section that is already collapsed even if it
            // shrank below the threshold: hiding them would leave no way to expand it.
            val showOverdueControls =
                isOverdueSection &&
                    isTodayAgenda &&
                    (collapsed || overdueCount >= AgendaPresets.LARGE_OVERDUE_THRESHOLD)
            // Keyed by the section's id, not its display name: the working day's
            // morning and afternoon blocks are both called "Work", and two headers
            // with one key take the list down with "Key ... was already used".
            item(key = "header-${section.id}") {
                AgendaSectionHeader(
                    name = section.name,
                    badge = section.badge,
                    collapsed = collapsed,
                    showOverdueControls = showOverdueControls,
                    onToggle = { onIntent(AgendaIntent.ToggleSection(section.id)) },
                    onViewAll = { onIntent(AgendaIntent.OpenOverdue) },
                    onAddClick = { onIntent(AgendaIntent.CreateInSection(section.id)) },
                )
            }

            if (!collapsed) {
                items(
                    items = section.tasks,
                    // Scoped to the section on purpose — and by its id, for the same
                    // reason as the header: two sections can share a display name.
                    // Presets are supposed to be mutually exclusive via `Section.discard`,
                    // but a task that matches two buckets would otherwise repeat this id
                    // and take the whole list down with "Key ... was already used" — a
                    // crash, not a wrong-looking row.
                    key = { "${section.id}/${it.task.id.value}" },
                ) { rowItem ->
                    AgendaTaskRow(
                        rowItem = rowItem,
                        isSelectionMode = isSelectionMode,
                        selectedTaskIds = selectedTaskIds,
                        onIntent = onIntent,
                        onOpenContextMenu = onOpenContextMenu,
                    )
                }
            }
        }
    }
}

/**
 * One task row of an agenda section: swipe to delete, the secondary-click menu,
 * selection, and the completion checkbox.
 */
@Composable
private fun AgendaTaskRow(
    rowItem: AgendaRowItem,
    isSelectionMode: Boolean,
    selectedTaskIds: ImmutableSet<TaskId>,
    onIntent: (AgendaIntent) -> Unit,
    onOpenContextMenu: (TaskUi, DpOffset) -> Unit,
) {
    val task = rowItem.task
    val isSelected = task.id in selectedTaskIds
    val taskUi =
        remember(task, rowItem, isSelected) {
            rowItem.toTaskUi(isSelected)
        }
    val rightClickModifier =
        if (!isSelectionMode) {
            Modifier.onSecondaryClick { offset ->
                onOpenContextMenu(taskUi, offset)
            }
        } else {
            Modifier
        }
    SwipeableTaskRow(
        onDelete = { onIntent(AgendaIntent.TaskDeleteClicked(task.id)) },
        secondaryClickModifier = rightClickModifier,
        isSelectionMode = isSelectionMode,
        content = {
            TaskRowFlat(
                task = taskUi,
                onToggleCompleted = { onIntent(AgendaIntent.TaskCheckClicked(task.id)) },
                onClick = {
                    if (isSelectionMode) {
                        onIntent(AgendaIntent.ToggleSelection(task.id))
                    } else {
                        onIntent(AgendaIntent.TaskClicked(task.id))
                    }
                },
                onLongClick =
                    if (!isSelectionMode) {
                        { onOpenContextMenu(taskUi, DpOffset.Zero) }
                    } else {
                        null
                    },
                showDivider = true,
            )
        },
    )
}

@Composable
private fun AgendaSectionHeader(
    name: String,
    badge: Int?,
    collapsed: Boolean,
    showOverdueControls: Boolean,
    onToggle: () -> Unit,
    onViewAll: () -> Unit,
    onAddClick: (() -> Unit)?,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showOverdueControls) {
                    IconButton(
                        onClick = onToggle,
                        modifier =
                            Modifier
                                .testTag(TestTags.agendaSectionToggle(name))
                                .semantics { stateDescription = if (collapsed) "Collapsed" else "Expanded" },
                    ) {
                        Icon(
                            imageVector = if (collapsed) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                            contentDescription = if (collapsed) "Expand $name" else "Collapse $name",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                val label = if (badge != null && badge > 0) "$name  ·  $badge" else name
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    // Tag on the leaf Text so it survives in the accessibility tree.
                    modifier = Modifier.testTag(TestTags.agendaSection(name)),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showOverdueControls) {
                    TextButton(
                        onClick = onViewAll,
                        modifier = Modifier.testTag(TestTags.agendaSectionViewAll(name)),
                    ) {
                        Text("View all")
                    }
                }
                if (onAddClick != null) {
                    IconButton(onClick = onAddClick) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Create in $name",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Preview
@Composable
private fun AgendaContentLoadingPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        AgendaContent(
            state = AgendaUiState.Loading,
            title = "Agenda",
            onIntent = {},
        )
    }

@Preview
@Composable
private fun AgendaContentErrorPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        AgendaContent(
            state = AgendaUiState.Error(message = "Failed to load agenda"),
            title = "Agenda",
            onIntent = {},
        )
    }

@Preview
@Composable
private fun AgendaContentEmptyPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        AgendaContent(
            state =
                AgendaUiState.Loaded(
                    sections = persistentListOf(),
                    today = PreviewSamples.today,
                ),
            title = "Agenda",
            onIntent = {},
        )
    }

@Preview
@Composable
private fun AgendaContentLoadedPreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        val today = PreviewSamples.today
        val yesterday = today.minus(1, DateTimeUnit.DAY)
        val tomorrow = today.plus(1, DateTimeUnit.DAY)

        val overdueTask =
            PreviewSamples.task(
                id = "t1",
                title = "Overdue task",
                dueDate = yesterday,
                completed = false,
            )
        val todayTask =
            PreviewSamples.task(
                id = "t2",
                title = "Due today",
                dueDate = today,
                completed = false,
            )
        val completedTask =
            PreviewSamples.task(
                id = "t3",
                title = "Completed task",
                dueDate = today,
                completed = true,
            )
        val pinnedTask =
            PreviewSamples.task(
                id = "t4",
                title = "Pinned task",
                dueDate = tomorrow,
                pinned = true,
            )
        val noDateTask =
            PreviewSamples.task(
                id = "t5",
                title = "No date set",
                dueDate = null,
                completed = false,
            )

        AgendaContent(
            state =
                AgendaUiState.Loaded(
                    sections =
                        persistentListOf(
                            RenderedSection(
                                id = "overdue",
                                name = "Overdue",
                                tasks =
                                    persistentListOf(
                                        AgendaRowItem(
                                            task = overdueTask,
                                            markings = persistentSetOf(TaskMarking.Overdue),
                                        ),
                                    ),
                                badge = 1,
                            ),
                            RenderedSection(
                                id = "today",
                                name = "Today",
                                tasks = persistentListOf(AgendaRowItem(task = todayTask, markings = persistentSetOf())),
                                badge = null,
                            ),
                            RenderedSection(
                                id = "completed",
                                name = "Completed",
                                tasks =
                                    persistentListOf(
                                        AgendaRowItem(
                                            task = completedTask,
                                            markings = persistentSetOf(TaskMarking.Completed),
                                        ),
                                    ),
                                badge = null,
                            ),
                            RenderedSection(
                                id = "upcoming",
                                name = "Upcoming",
                                tasks =
                                    persistentListOf(
                                        AgendaRowItem(
                                            task = pinnedTask,
                                            markings = persistentSetOf(TaskMarking.Pinned),
                                        ),
                                        AgendaRowItem(
                                            task = noDateTask,
                                            markings = persistentSetOf(TaskMarking.NoDate),
                                        ),
                                    ),
                                badge = null,
                            ),
                        ),
                    today = today,
                ),
            title = "My Agenda",
            onIntent = {},
            onSavedViewsClick = {},
            onSaveCurrentClick = {},
        )
    }

@Preview
@Composable
private fun AgendaContentSelectionModePreview() =
    PreviewThemed(darkTheme = false, useSurface = false) {
        val today = PreviewSamples.today

        val task1 = PreviewSamples.task(id = "t1", title = "Task 1", dueDate = today)
        val task2 = PreviewSamples.task(id = "t2", title = "Task 2", dueDate = today)

        AgendaContent(
            state =
                AgendaUiState.Loaded(
                    sections =
                        persistentListOf(
                            RenderedSection(
                                id = "today",
                                name = "Today",
                                tasks =
                                    persistentListOf(
                                        AgendaRowItem(task = task1, markings = persistentSetOf()),
                                        AgendaRowItem(task = task2, markings = persistentSetOf()),
                                    ),
                                badge = null,
                            ),
                        ),
                    today = today,
                    isSelectionMode = true,
                    selectedTaskIds = persistentSetOf(TaskId.fromString("t1")),
                ),
            title = "Agenda",
            onIntent = {},
        )
    }

@Preview
@Composable
private fun AgendaContentDarkPreview() =
    PreviewThemed(darkTheme = true, useSurface = false) {
        val today = PreviewSamples.today

        AgendaContent(
            state =
                AgendaUiState.Loaded(
                    sections =
                        persistentListOf(
                            RenderedSection(
                                id = "today",
                                name = "Today",
                                tasks =
                                    persistentListOf(
                                        AgendaRowItem(
                                            task = PreviewSamples.task(id = "t1", title = "Review PR", dueDate = today),
                                        ),
                                        AgendaRowItem(
                                            task =
                                                PreviewSamples.task(
                                                    id = "t2",
                                                    title = "Send report",
                                                    dueDate = today,
                                                ),
                                        ),
                                    ),
                                badge = null,
                            ),
                        ),
                    today = today,
                ),
            title = "Agenda",
            onIntent = {},
            onSavedViewsClick = {},
            onSaveCurrentClick = {},
        )
    }

/**
 * Registers [id] as a spotlight target only when a registry is in play.
 *
 * The onboarding tour is not something every caller of this screen knows about, so the
 * default is `null` and the modifier collapses to itself. Registering unconditionally
 * would mean every preview and every test built a registry nobody reads.
 */
private fun Modifier.spotlightAnchorIfRegistered(
    id: SpotlightAnchorId,
    registry: SpotlightAnchorRegistry?,
): Modifier = if (registry == null) this else spotlightAnchor(id, registry)
