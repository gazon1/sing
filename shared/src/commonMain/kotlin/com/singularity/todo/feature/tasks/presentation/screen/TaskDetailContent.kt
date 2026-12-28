// `now` is a required parameter, passed on to `TimeEntryEditorSheet` and to the
// nested `TaskEditorContent`. It used to be read here as `Clock.System.now()`
// behind a file-level suppression, whose recorded reason was that threading it is
// four signature changes across three screens "ending in a call no desktop Compose
// test on this host can execute (#201)". The four signatures are made; the reason
// described a difficulty rather than a blocker, and a suppression justified by work
// not yet done tends to outlive the work.

package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.refresh.RefreshableContent
import com.singularity.todo.core.ui.components.BlockedCompletionDialog
import com.singularity.todo.core.ui.components.ImeAwareNavigationBackHandler
import com.singularity.todo.core.ui.components.Notification
import com.singularity.todo.core.ui.components.NotificationHost
import com.singularity.todo.core.ui.components.OverlayState
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.detail.SavedPillState
import com.singularity.todo.core.ui.detail.rememberSavedPillState
import com.singularity.todo.core.ui.rememberCurrentResourceEnvironment
import com.singularity.todo.feature.tasks.domain.state.FirstRun
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.presentation.commands.PublishTaskCommands
import com.singularity.todo.feature.tasks.presentation.components.TaskAiBottomSheet
import com.singularity.todo.feature.tasks.presentation.components.detail.LocalTitleEditRequest
import com.singularity.todo.feature.tasks.presentation.components.detail.TitleEditRequest
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.timetracking.presentation.components.TimeEntryEditorSheet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.ResourceEnvironment
import kotlin.time.Instant

/**
 * The task detail, as a screen.
 *
 * ## The order of the screen
 *
 * Top to bottom: the hero (the title and the description), the offers — the first-run
 * banner and the stack of pending AI proposals — the attribute rows (the priority, the
 * estimate, the due date, the start date, the project, the tags, the recurrence, the
 * pin and the workflow state), and then the task's own sections (the related tasks,
 * tags, checklist items, subtasks, attachments, backlinks, series card, timer and
 * logbook).
 *
 * The offers have a place of their own: they sit above the attribute rows for every
 * task, and where they sit does not depend on which sections the task happens to carry.
 * An offer a person is meant to act on is reachable without scrolling past the whole
 * task. The attribute rows keep the order they have always had.
 */
@Composable
fun TaskDetailContent(
    coordinator: TaskDetailCoordinator,
    modifier: Modifier = Modifier,
    now: Instant,
    today: () -> LocalDate,
) {
    val state by coordinator.stateFlow.collectAsStateWithLifecycle()
    val navigator = LocalTasksNavigator.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // The pill that says an inline edit landed — the same state holder the note editor
    // uses. The screen is the single collector of this channel, so it pulses the holder
    // here rather than collecting the flow a second time.
    val savedPill = rememberSavedPillState()
    // Separate flag rather than one `showSheet` enum: the two sheets are
    // reachable from two different sections far apart in the list, and an enum
    // would mean every call site names a state it does not own.
    var showAiSheet by rememberSaveable { mutableStateOf(false) }
    var showTimeEntrySheet by rememberSaveable { mutableStateOf(false) }
    val sheets = rememberOverlayState<TaskEditorSheet>()
    // The request that turns the title into a field without a tap: the
    // keyboard's way of editing the task that is on screen. It is owned here,
    // by the screen that outlives a single frame of its state, and the row
    // that shows the title watches it.
    val titleEdit = remember { TitleEditRequest() }
    // One collector, one owner.
    //
    // The events live in a channel, and a channel has one consumer: two
    // collectors of the same flow split the events between them, and each
    // collector keeps only the ones it recognises. This screen had two — one
    // for the "saved" message, one inside NotificationHost — so whether the
    // undo toast appeared was a matter of which collector the event landed in.
    // The delete flow measured it landing wrong: after "Удалить" the undo
    // toast was not on the screen at all.
    //
    // So the screen collects once and hands the notifications over.
    val notifications = remember { Channel<Notification>(Channel.BUFFERED) }

    TaskDetailEventHost(
        coordinator = coordinator,
        notifications = notifications,
        snackbarHostState = snackbarHostState,
        savedPill = savedPill,
        scope = scope,
        onNavigateBack = { navigator.back() },
    )

    // The system back press means what the editor's back button means — and
    // with the keyboard open it means "close the keyboard" first. The task
    // detail edits its title and its description in place, so a back press
    // that leaves the screen while the keyboard is up throws the edit away.
    //
    // With the keyboard down, the back press is the navigation's: the screen
    // does not listen for it, so the navigation can preview the pop and let it
    // follow the finger. What the screen still owes the pop — the draft that
    // has to be written before the entry leaves — rides along with it.
    ImeAwareNavigationBackHandler()

    // The draft is this entry's own business, and this entry's own disposal asks
    // for it: when the entry leaves the composition — a pop, a graph that is left,
    // a completed predictive gesture — the draft is written here.
    //
    // It used to be registered with the navigation, so that the pop would run it.
    // That made the flush the *navigation's* business, and the navigation is not
    // the only thing being popped: an app-wide registry of such callbacks runs
    // the actions of whichever entry happens to be leaving (#3298). The entry
    // knows its own draft, so the entry asks for the write itself.
    //
    // The write itself belongs to the writer's scope, so it lands even though this
    // entry's ViewModel — and its scope — are cleared right after this.
    //
    // Flush order: the editor's fields push their text into the draft (the editor is
    // the child, and the children are disposed first), and then this disposal writes
    // the draft. The write therefore carries the last keystroke: the bridge's own
    // disposal push is not enough for the very first unsaved keystroke, which is why
    // the editor asks for the flush through handles bound to the live fields.
    DisposableEffect(coordinator) {
        onDispose {
            coordinator.flushDraft()
        }
    }

    NotificationHost(
        events = notifications.receiveAsFlow(),
        onNavigateBack = { navigator.back() },
    )

    val context =
        TaskDetailContext(
            coordinator = coordinator,
            sheets = sheets,
            titleEdit = titleEdit,
            notifications = notifications,
            snackbarHostState = snackbarHostState,
            savedPill = savedPill,
            now = now,
            today = today,
        )
    val overlays =
        TaskDetailOverlays(
            showAiSheet = showAiSheet,
            showTimeEntrySheet = showTimeEntrySheet,
            onShowAiSheet = { showAiSheet = true },
            onDismissAiSheet = { showAiSheet = false },
            onShowTimeEntrySheet = { showTimeEntrySheet = true },
            onDismissTimeEntrySheet = { showTimeEntrySheet = false },
        )

    CompositionLocalProvider(LocalTitleEditRequest provides titleEdit) {
        Box(modifier = modifier.fillMaxSize()) {
            RefreshableContent {
                when (val s = state) {
                    TaskDetailUiState.Loading -> {
                        LoadingState()
                    }

                    is TaskDetailUiState.Error -> {
                        ErrorState(
                            message = s.message,
                            onRetry = { coordinator.retry() },
                        )
                    }

                    is TaskDetailUiState.Loaded -> {
                        TaskDetailLoadedContent(
                            state = s,
                            context = context,
                            overlays = overlays,
                        )
                    }
                }
            }
        }
    }
}

// ─── The screen's own state ──────────────────────────────────────────────────

/**
 * What the screen owns and hands down: the coordinator, the sheet state, the
 * notification channel and the two things that outlive a single frame.
 */
internal data class TaskDetailContext(
    val coordinator: TaskDetailCoordinator,
    val sheets: OverlayState<TaskEditorSheet>,
    /** The request that turns the title into a field, without a tap. */
    val titleEdit: TitleEditRequest,
    val notifications: Channel<Notification>,
    val snackbarHostState: SnackbarHostState,
    val savedPill: SavedPillState,
    val now: Instant,
    /** The local date of the moment a command runs. */
    val today: () -> LocalDate,
)

/**
 * The two sheets the screen opens over the editor.
 *
 * The flags are owned by the root and not by the loaded branch: a sheet that is
 * open while the state leaves [TaskDetailUiState.Loaded] must come back when it
 * returns, and a flag owned by the branch would be gone by then.
 */
internal data class TaskDetailOverlays(
    val showAiSheet: Boolean,
    val showTimeEntrySheet: Boolean,
    val onShowAiSheet: () -> Unit,
    val onDismissAiSheet: () -> Unit,
    val onShowTimeEntrySheet: () -> Unit,
    val onDismissTimeEntrySheet: () -> Unit,
)

// ─── The events ──────────────────────────────────────────────────────────────

/**
 * The screen's one collector of the coordinator's events.
 *
 * One collector, one owner — see the note on the channel in [TaskDetailContent].
 */
@Composable
private fun TaskDetailEventHost(
    coordinator: TaskDetailCoordinator,
    notifications: Channel<Notification>,
    snackbarHostState: SnackbarHostState,
    savedPill: SavedPillState,
    scope: CoroutineScope,
    onNavigateBack: () -> Unit,
) {
    // The environment the title is read in. The event arrives outside any
    // composition, so the words are read with the environment this screen
    // composes in — the language the rest of the screen is drawn in.
    //
    // The collector below is keyed on the event flow and does not restart when
    // the language changes, so the environment it uses has to be the current
    // one: a value captured when the collector started would say the next
    // offer in the language the screen was in when it started. The state is
    // written on every recomposition and read on every event, so the
    // collector keeps running and still reads the language that is in force
    // now.
    val environment = rememberCurrentResourceEnvironment()
    LaunchedEffect(coordinator.events) {
        coordinator.events.collect { event ->
            handleTaskDetailEvent(
                event = event,
                coordinator = coordinator,
                notifications = notifications,
                snackbarHostState = snackbarHostState,
                savedPill = savedPill,
                scope = scope,
                environment = environment.value,
                onNavigateBack = onNavigateBack,
            )
        }
    }
}

/**
 * What the screen does with one event of the coordinator.
 *
 * Every branch ends in one of the three ways the screen talks back: the pill,
 * the snackbar, or the notification host.
 */
private suspend fun handleTaskDetailEvent(
    event: TaskDetailUiEvent,
    coordinator: TaskDetailCoordinator,
    notifications: Channel<Notification>,
    snackbarHostState: SnackbarHostState,
    savedPill: SavedPillState,
    scope: CoroutineScope,
    environment: ResourceEnvironment,
    onNavigateBack: () -> Unit,
) {
    when (event) {
        // A debounced inline edit landed. Pulse the pill without a snackbar:
        // autosaves on every pause are not operations the user asked for.
        TaskDetailUiEvent.SavedPulse -> {
            savedPill.pulse()
        }

        is TaskDetailUiEvent.Saved -> {
            scope.launch {
                snackbarHostState.showSnackbar(
                    message = event.message,
                    duration = SnackbarDuration.Short,
                )
            }
        }

        is TaskDetailUiEvent.Error -> {
            notifications.send(Notification.Error(event.message))
        }

        TaskDetailUiEvent.NavigateBack -> {
            notifications.send(Notification.NavigateBack)
        }

        // The undo events: the screen shows the offer they mean, and nothing
        // else. The list is spelled out rather than caught by an `else`, so a
        // new event has to say what the screen does with it.
        is TaskDetailUiEvent.UndoDelete,
        is TaskDetailUiEvent.UndoArchive,
        is TaskDetailUiEvent.UndoRemoveTag,
        is TaskDetailUiEvent.UndoDeleteChecklistItem,
        is TaskDetailUiEvent.UndoDeleteSubtask,
        is TaskDetailUiEvent.UndoDeleteSeries,
        -> {
            val undo =
                event.toUndoNotification(
                    environment = environment,
                    onRestore = { coordinator.onIntent(it) },
                    onDeclined = onNavigateBack,
                )
            if (undo != null) {
                notifications.send(undo)
            }
        }
    }
}

// ─── The loaded task ─────────────────────────────────────────────────────────

/**
 * The task, once the coordinator has loaded it: the editor, the sheets over it
 * and the confirmation of a close the task's prerequisites forbid.
 */
@Composable
private fun TaskDetailLoadedContent(
    state: TaskDetailUiState.Loaded,
    context: TaskDetailContext,
    overlays: TaskDetailOverlays,
) {
    // The commands of this task. The screen publishes them, and the keyboard
    // and the command palette run the same ones: there is one action per
    // command, and the task is written by the coordinator's own intents.
    PublishTaskCommands(
        state = state,
        coordinator = context.coordinator,
        sheets = context.sheets,
        onEditTitle = context.titleEdit::request,
        today = context.today,
    )

    // The offers the screen makes to the person: the first-run banner and the
    // pending AI proposals.
    //
    // `Unresolved` means the coordinator's cold-start work has not landed yet —
    // there is nothing to show, and inventing an empty offer would flash a
    // section that disappears a frame later.
    val offers =
        when (val extras = state.extras) {
            is TaskDetailExtras.Unresolved -> null
            is TaskDetailExtras.Ready -> extras
        }
    val banner =
        taskDetailOffersSlot(
            firstRun = offers?.firstRun ?: FirstRun.Unresolved,
            proposals = offers?.proposals ?: persistentListOf(),
            proposalFailures = offers?.proposalFailures ?: persistentMapOf(),
            coordinator = context.coordinator,
            onAskAi = overlays.onShowAiSheet,
        )

    TaskDetailEditor(
        state = state,
        context = context,
        overlays = overlays,
        banner = banner,
    )

    TaskDetailOverlaysHost(
        state = state,
        context = context,
        overlays = overlays,
    )

    // A task with an unfinished prerequisite is not closed on the first
    // request. The dialog is drawn from the state, so it survives a rotation
    // instead of disappearing under the user's finger.
    val pendingBlockedClose = state.pendingBlockedClose
    if (pendingBlockedClose != null) {
        BlockedCompletionDialog(
            taskTitle = pendingBlockedClose.taskTitle,
            blockerTitles = pendingBlockedClose.blockerTitles,
            onConfirm = {
                context.coordinator.onIntent(
                    TaskDetailIntent.Domain.ConfirmBlockedClose(pendingBlockedClose.taskId),
                )
            },
            onDismiss = { context.coordinator.onIntent(TaskDetailIntent.Domain.DismissBlockedClose) },
        )
    }
}

/**
 * The two sheets the screen opens over the editor: the AI actions and the manual
 * time entry.
 */
@Composable
private fun TaskDetailOverlaysHost(
    state: TaskDetailUiState.Loaded,
    context: TaskDetailContext,
    overlays: TaskDetailOverlays,
) {
    val ui = state.ui
    if (overlays.showAiSheet) {
        TaskAiBottomSheet(
            task = ui.task,
            onAction = { action ->
                context.coordinator.onIntent(TaskDetailIntent.Domain.RunAiAction(action))
                overlays.onDismissAiSheet()
            },
            onDismiss = overlays.onDismissAiSheet,
        )
    }

    if (overlays.showTimeEntrySheet) {
        TimeEntryEditorSheet(
            taskStartedAtMs = ui.task.createdAt.toEpochMilliseconds(),
            now = context.now,
            onSave = { startedAtMs, endedAtMs, kind, note ->
                context.coordinator.onIntent(
                    TaskDetailIntent.Domain.CreateManual(
                        startedAtMs = startedAtMs,
                        endedAtMs = endedAtMs,
                        kind = kind,
                        note = note,
                    ),
                )
                overlays.onDismissTimeEntrySheet()
            },
            onDismiss = overlays.onDismissTimeEntrySheet,
        )
    }
}

// ─── Loading / Error ─────────────────────────────────────────────────────────

@Composable
private fun LoadingState() {
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(modifier = Modifier.height(8.dp))
        TextButton(onClick = onRetry) {
            Text("Retry")
        }
    }
}
