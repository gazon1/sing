package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.core.ui.components.CollectEvents
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.components.sheet.BottomSheetHost
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.domain.state.ProjectDetailUiEvent
import com.singularity.todo.feature.projects.presentation.components.ActiveSheet
import com.singularity.todo.feature.projects.presentation.components.ActiveSheetCodec
import com.singularity.todo.feature.projects.presentation.components.ConfirmBlockedCloseDialog
import com.singularity.todo.feature.projects.presentation.components.CurrentProjectContent
import com.singularity.todo.feature.projects.presentation.components.ProjectBriefSheet
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailActions
import com.singularity.todo.feature.projects.presentation.components.ProjectDetailSheetsHost
import com.singularity.todo.feature.projects.presentation.nav.LocalProjectsNavigator
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.projects.presentation.state.ProjectDetailUiState
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.launch
import kotlin.time.Clock

// ─── Content ─────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongMethod")
@Composable
fun ProjectDetailContent(
    viewModel: ProjectDetailViewModel,
    modifier: Modifier = Modifier,
) {
    val nav = LocalProjectsNavigator.current
    // The state is kept as a State, not as a value: the bar hands its title to
    // the shell, which draws it in the shell's own composition, and the shell
    // has to read the state itself. A value read here would be read once, and
    // the shell would draw the name the project had when the bar published.
    val state = viewModel.stateFlow.collectAsStateWithLifecycle()
    val lastEditedAt by viewModel.lastEditedAt.collectAsStateWithLifecycle()
    val clock: Clock = viewModel.clock
    val sheets = rememberOverlayState<ActiveSheet>(codec = ActiveSheetCodec)
    val snackbarHostState = remember { SnackbarHostState() }
    val draftState by viewModel.draftState.state.collectAsStateWithLifecycle()
    val recentEmojis by viewModel.recentEmojis.collectAsStateWithLifecycle(persistentListOf())
    val briefState by viewModel.briefState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val actions = rememberProjectDetailActions(sheets = sheets, nav = nav, viewModel = viewModel)

    CollectEvents(viewModel.events) { event ->
        when (event) {
            ProjectDetailUiEvent.NavigateBack -> {
                nav.back()
            }

            is ProjectDetailUiEvent.ShowError -> {
                scope.launch {
                    snackbarHostState.showSnackbar(event.message)
                }
            }

            is ProjectDetailUiEvent.UndoDeleteTask -> {
                scope.launch {
                    val result =
                        snackbarHostState.showSnackbar(
                            message = "Task deleted",
                            actionLabel = "Undo",
                        )
                    if (result == SnackbarResult.ActionPerformed) {
                        viewModel.onIntent(ProjectDetailIntent.Domain.RestoreTask(event.taskId))
                    }
                }
            }
        }
    }

    // The inline edits are debounced, and a user who types and navigates away in the same
    // frame would otherwise leave the entry without its last keystroke: the debounce is a
    // child of this screen's ViewModel, so it dies with the disposal that asked for it.
    // The task detail screen flushes its draft the same way on dispose; the project
    // detail drafts are the same shape (name + description) and the same loss, so the
    // draft is written on dispose too.
    //
    // The write belongs to the ViewModel, not to this screen: it runs in a scope of its
    // own so that it outlives the ViewModel's destruction, and it is the ViewModel that
    // knows which values the last write carried — that is how the write here and the write
    // the back button awaits do not happen twice.
    //
    // The hero's fields are owned text, so they take a flush handle: the handle pushes the
    // field's current text into the ViewModel immediately (the bridge's own push lands a
    // beat later, on the next frame), and only then does the ViewModel write its draft.
    // That is what recovers an edit made before the bridge's first upstream push.
    //
    // The handle is flushed by the hero itself, in the hero's own disposal: the bridge
    // unbinds a handle when the field leaves the composition, and this effect is registered
    // before the Scaffold — so it is disposed *after* the hero's, when the handles are
    // already unbound. Asking here would flush nothing. The order that makes it work is the
    // hero's: the hero's fields are pushed into the draft first, and the draft is written
    // here, afterwards.
    val nameFlush = remember { TextFieldFlush() }
    val descriptionFlush = remember { TextFieldFlush() }
    DisposableEffect(viewModel) {
        onDispose {
            viewModel.flushDraftOnDispose()
        }
    }

    val contentState = state.value
    Scaffold(
        modifier = modifier,
        topBar = {
            ProjectDetailTopBar(
                state = state,
                actions = actions,
                onBack = {
                    // The save lands before the screen goes.
                    //
                    // The text lives in the field until the bridge pushes it upstream, and
                    // the push is asynchronous — a keystroke in the same frame as the tap
                    // is still in the field. Flush the fields into the draft first; only
                    // then write the draft. The write outlives the screen, but a
                    // navigation that does not wait for it leaves the user with an edit
                    // that may or may not have been saved. Awaiting it makes the outcome
                    // known: the screen is left when the write landed, and stays — with
                    // the failure told to the user — when it did not.
                    nameFlush.flush()
                    descriptionFlush.flush()
                    scope.launch {
                        if (viewModel.flushDraft().isSuccess) nav.back()
                    }
                },
            )
        },
        bottomBar = {
            if (contentState is ProjectDetailUiState.Content) {
                ProjectBottomActionBar(
                    isArchived = contentState.ui.project.isDeleted,
                    actions = actions,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        when (val s = contentState) {
            ProjectDetailUiState.Loading -> {
                LoadingIndicator(Modifier.padding(padding))
            }

            is ProjectDetailUiState.Error -> {
                EmptyState(
                    title = s.message,
                    modifier = Modifier.padding(padding),
                )
            }

            ProjectDetailUiState.NotFound -> {
                EmptyState(
                    title = "Project not found",
                    modifier = Modifier.padding(padding),
                )
            }

            is ProjectDetailUiState.Content -> {
                Column(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(padding)
                            .imePadding(),
                ) {
                    ProjectHeroSection(
                        ui = s.ui,
                        lastEditedAt = lastEditedAt,
                        now = clock.now(),
                        nameSource = draftState.nameSource,
                        descriptionSource = draftState.descriptionSource,
                        nameFlush = nameFlush,
                        descriptionFlush = descriptionFlush,
                        actions = actions,
                    )
                    ProjectMetaChipsRow(ui = s.ui, actions = actions)
                    ProjectBodySection(
                        ui = s.ui,
                        hideCompleted = s.hideCompleted,
                        hideBlocked = s.hideBlocked,
                        availableTasks = s.availableTasks,
                        actions = actions,
                        nav = nav,
                    )
                }
            }
        }
    }

    // ─── Sheets ────────────────────────────────────────────────────────────
    ProjectDetailSheets(
        sheets = sheets,
        content = contentState as? ProjectDetailUiState.Content,
        actions = actions,
        recentEmojis = recentEmojis,
    )

    // A project whose task has an unfinished prerequisite is not closed on the
    // first request. The dialog is drawn from the state, so it survives a rotation
    // instead of disappearing under the user's finger.
    BlockedCloseDialog(content = contentState as? ProjectDetailUiState.Content, actions = actions)

    // The brief is drawn over the whole screen, so it is not one of the overlay
    // sheets: it has its own state, and it comes and goes with it.
    ProjectBriefSheet(
        state = briefState,
        onDismiss = { actions.onDismissBrief() },
    )
}

// ─── Blocked close ─────────────────────────────────────────────────────────────

/**
 * The confirmation shown when a project cannot be closed yet because one of its
 * tasks has an unfinished prerequisite.
 *
 * Extracted from [ProjectDetailContent] so the screen's own length stays inside
 * the complexity budget.
 */
@Composable
private fun BlockedCloseDialog(
    content: ProjectDetailUiState.Content?,
    actions: ProjectDetailActions,
) {
    val pending = content?.pendingCloseConfirmation ?: return
    ConfirmBlockedCloseDialog(
        blockedTaskTitles = pending.blockedTaskTitles,
        openTaskCount = pending.openTaskCount,
        onConfirm = { actions.onConfirmCloseProject() },
        onDismiss = { actions.onDismissCloseProject() },
    )
}

// ─── Sheets ─────────────────────────────────────────────────────────────────

/**
 * Renders the bottom-sheet overlay for project detail editing.
 *
 * Extracted from [ProjectDetailContent] to keep the main composable under the
 * [LongMethod] complexity threshold (80 lines).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectDetailSheets(
    sheets: OverlayState<ActiveSheet>,
    content: ProjectDetailUiState.Content?,
    actions: ProjectDetailActions,
    recentEmojis: ImmutableList<String>,
) {
    if (sheets.sheet != null) {
        BottomSheetHost(onDismiss = { sheets.dismissSheet() }) {
            ProjectDetailSheetsHost(
                activeSheet = sheets.sheet,
                currentContent =
                    content?.let { c ->
                        CurrentProjectContent(
                            name = c.ui.project.name,
                            color = c.ui.project.color,
                            icon = c.ui.project.icon,
                            parentId = c.ui.parent?.id,
                            dueDate = c.ui.project.dueDate,
                            isArchived = c.ui.project.isDeleted,
                            openTaskCount = c.ui.totalCount - c.ui.completedCount,
                            childProjects = c.ui.childProjects,
                            reminderOffset =
                                c.ui.reminderOffsetMinutes?.let { m ->
                                    ReminderOffset.entries.firstOrNull { it.minutes == m }
                                },
                            defaultReminderOffset = c.ui.defaultReminderOffset,
                            actions = actions,
                            tagGroups = c.tagGroups,
                            inheritedTagGroupIds = c.ui.inheritedTagGroupIds,
                        )
                    },
                parentOptions = content?.parentOptions ?: persistentListOf(),
                tagGroups = content?.tagGroups ?: persistentListOf(),
                inheritedTagGroupIds = content?.ui?.inheritedTagGroupIds ?: persistentSetOf(),
                recentEmojis = recentEmojis,
                onSheetDismiss = { sheets.dismissSheet() },
            )
        }
    }
}

// ─── Actions factory ─────────────────────────────────────────────────────────

/**
 * Builds the [ProjectDetailActions] dispatcher for [ProjectDetailContent].
 *
 * Routing intents ([ProjectDetailIntent.Routing]) are pure screen concerns — they open a
 * sheet on [sheets] or push a child route via [nav] — so they never reach the ViewModel.
 * Domain intents go straight to [ProjectDetailViewModel.onIntent].
 *
 * Hoisted out of the composable so the `when` is a top-level, exhaustively-checked
 * expression instead of an anonymous lambda. `remember` is keyed on all three
 * collaborators: an unkeyed `remember` would capture a stale [nav] (from
 * [LocalProjectsNavigator.current]) for the lifetime of the composition.
 */
@Composable
private fun rememberProjectDetailActions(
    sheets: OverlayState<ActiveSheet>,
    nav: ProjectsNavigator,
    viewModel: ProjectDetailViewModel,
): ProjectDetailActions =
    remember(sheets, nav, viewModel) {
        ProjectDetailActions { intent ->
            when (intent) {
                is ProjectDetailIntent.Routing.OpenColorSheet -> {
                    sheets.show(ActiveSheet.PickColor)
                }

                is ProjectDetailIntent.Routing.OpenIconSheet -> {
                    sheets.show(ActiveSheet.PickIcon)
                }

                is ProjectDetailIntent.Routing.OpenParentSheet -> {
                    sheets.show(
                        ActiveSheet.PickParent(intent.currentParentId),
                    )
                }

                is ProjectDetailIntent.Routing.OpenDueDateSheet -> {
                    sheets.show(ActiveSheet.PickDueDate)
                }

                is ProjectDetailIntent.Routing.OpenChildrenSheet -> {
                    sheets.show(ActiveSheet.ShowChildren)
                }

                is ProjectDetailIntent.Routing.OpenInheritedTagGroupsSheet -> {
                    sheets.show(
                        ActiveSheet.PickInheritedTagGroups,
                    )
                }

                is ProjectDetailIntent.Routing.OpenDeleteSheet -> {
                    sheets.show(ActiveSheet.ConfirmDelete)
                }

                is ProjectDetailIntent.Routing.OpenArchiveSheet -> {
                    sheets.show(ActiveSheet.ConfirmArchive)
                }

                is ProjectDetailIntent.Routing.OpenCloseSheet -> {
                    sheets.show(ActiveSheet.ConfirmClose)
                }

                is ProjectDetailIntent.Routing.OpenReminderSheet -> {
                    sheets.show(ActiveSheet.PickReminder)
                }

                is ProjectDetailIntent.Routing.OpenAttachmentSheet -> {
                    sheets.show(ActiveSheet.AddAttachment)
                }

                is ProjectDetailIntent.Routing.NavigateToChild -> {
                    nav.openDetail(intent.projectId)
                }

                is ProjectDetailIntent.Domain -> {
                    viewModel.onIntent(intent)
                }
            }
        }
    }
