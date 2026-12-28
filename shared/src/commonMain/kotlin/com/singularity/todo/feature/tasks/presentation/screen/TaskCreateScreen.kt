package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.notifications.NotificationSettingsPort
import com.singularity.todo.core.notifications.rememberNotificationPermissionRequester
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.CollectEvents
import com.singularity.todo.core.ui.components.DiscardChangesDialog
import com.singularity.todo.core.ui.components.ImeAwareBackHandler
import com.singularity.todo.core.ui.components.rememberOverlayState
import com.singularity.todo.core.ui.textfields.TextFieldFlush
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.state.TaskCreateDiscardState
import com.singularity.todo.feature.tasks.domain.state.TaskCreateError
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskCreateSeed
import com.singularity.todo.feature.tasks.domain.state.TaskCreateUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskEditorSheet
import com.singularity.todo.feature.tasks.domain.state.TaskTitleValidation
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskCreateEditorContent
import com.singularity.todo.feature.tasks.presentation.components.detail.TaskSaveBar
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.task_recurrence_dropped
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Task create screen for the tasks nested navigation graph.
 * Reads [LocalTasksNavigator] for all navigation — no callbacks needed.
 *
 * Uses [org.koin.compose.viewmodel.koinViewModel] with [parametersOf] for
 * per-entry ViewModel scoping (requires [rememberViewModelStoreNavEntryDecorator]
 * in the NavDisplay entry decorators).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun TaskCreateScreen(
    initialDueDate: LocalDate?,
    draftKey: String? = null,
    initialProjectId: ProjectId? = null,
    initialTagIds: ImmutableSet<TagId> = persistentSetOf(),
) {
    val vm: TaskCreateViewModel =
        koinViewModel {
            parametersOf(
                TaskCreateSeed(
                    initialDueDate = initialDueDate,
                    draftKey = draftKey,
                    initialProjectId = initialProjectId,
                    initialTagIds = initialTagIds,
                ),
            )
        }
    // The injected clock, not the system one. This screen hands `now` down to the
    // editor and stamps draft attachments with it, so a test that pins a clock in
    // Koin controls both. `koinInject` rather than a parameter: this is a nav
    // entry, and a parameter would have to be threaded from the graph for the
    // sake of a value the graph already provides.
    val clock: Clock = koinInject()
    val now: Instant = clock.now()
    val navigator = LocalTasksNavigator.current

    val state by vm.stateFlow.collectAsStateWithLifecycle()
    val discardState by vm.discardState.collectAsStateWithLifecycle()
    val createError by vm.createError.collectAsStateWithLifecycle()
    val projectsRepo: ProjectsRepository = koinInject()
    val internalLinkRepo: InternalLinkRepository = koinInject()
    // The reminder the draft carries is a promise of a notification, so the
    // editor says whether the promise can be kept before the person picks an
    // offset — the same two facts the task detail reads.
    val notificationPermission = rememberNotificationPermissionRequester()
    val notificationSettings: NotificationSettingsPort = koinInject()
    val projects by projectsRepo.observeAll().collectAsStateWithLifecycle(initialValue = emptyList())
    val selectedProject = state.draft.projectId?.let { id -> projects.firstOrNull { it.id.value == id } }
    val snackbarHostState = remember { SnackbarHostState() }

    // The editor's fields push their text upstream asynchronously — the push is
    // observed, so it lands a beat after the keystroke. The save writes the draft,
    // so it has to ask for the pushes to happen now, or it writes the text from
    // before the last keystroke.
    val titleFlush = remember { TextFieldFlush() }
    val descriptionFlush = remember { TextFieldFlush() }

    var showDiscard by remember { mutableStateOf(false) }
    var isNavigatingBack by remember { mutableStateOf(false) }
    // Whether the person has thrown the draft away. Set the moment they
    // confirm it, so the editor is closed from that frame on — the ViewModel's
    // own state says the same thing, but it says it a step later: the state
    // returns to Idle when the cleanup is through, and an editor that came back
    // for that one frame would show the thrown-away text again on its way out.
    var discardStarted by remember { mutableStateOf(false) }
    val sheets = rememberOverlayState<TaskEditorSheet>()

    CollectEvents(vm.events) { event ->
        when (event) {
            TaskCreateUiEvent.Saved,
            TaskCreateUiEvent.DiscardCompleted,
            -> {
                isNavigatingBack = true
                navigator.back()
            }
        }
    }

    // A pristine form is not an edit in progress: the red line appears once the
    // person has touched the draft or tried to save it, not on the first frame.
    // The disabled button already says what is missing, and a complaint before
    // the first keystroke reads as a screen that opened broken (UXF-12).
    //
    // The ViewModel says what happened — the title cannot be saved, the rule was
    // dropped — and the screen says it in words. The wording of the title is the
    // one the editors have always shared, so the create screen and the detail
    // screen say the same thing about the same title (#2330).
    val titleError =
        if (createError == TaskCreateError.TitleRequired) {
            TaskTitleValidation.REQUIRED_MESSAGE
        } else {
            null
        }

    // A failed discard keeps the editor closed: the discarded draft is still in
    // the store, and an editor that opened over it would let the next editor
    // restore the text the person threw away (#3380). The snackbar offers the
    // retry that clears the keys once more — the clears are idempotent.
    LaunchedEffect(discardState) {
        val failed = discardState as? TaskCreateDiscardState.Failed ?: return@LaunchedEffect
        val result =
            snackbarHostState.showSnackbar(
                message = failed.message,
                actionLabel = DISCARD_RETRY_LABEL,
            )
        if (result == SnackbarResult.ActionPerformed) {
            vm.onIntent(TaskCreateIntent.RetryDiscard)
        }
    }

    LaunchedEffect(state.error) {
        val message = state.error ?: return@LaunchedEffect
        if (message != TaskTitleValidation.REQUIRED_MESSAGE) {
            snackbarHostState.showSnackbar(message)
        }
    }

    // The recurrence rule was dropped: the draft cannot repeat on several dates,
    // and the person is told so in the language the screen is drawn in (#2330).
    val recurrenceDroppedMessage = stringResource(Res.string.task_recurrence_dropped)
    LaunchedEffect(createError) {
        if (createError == TaskCreateError.RecurrenceDropped) {
            snackbarHostState.showSnackbar(recurrenceDroppedMessage)
        }
    }

    val guardedBack: () -> Unit = {
        when (
            taskCreateBackAction(
                isNavigatingBack = isNavigatingBack,
                isSaving = state.isSaving,
                discardState = discardState,
                isDirty = state.isDirty,
            )
        ) {
            TaskCreateBackAction.Ignore -> Unit
            TaskCreateBackAction.ConfirmDiscard -> showDiscard = true
            TaskCreateBackAction.NavigateBack -> navigator.back()
        }
    }

    // The system back press goes through the same guard as the header's button.
    // Without this, the button asked "discard?" and the gesture did not: the
    // gesture popped the screen and the typed title was lost. With the keyboard
    // open, the gesture closes the keyboard first — that is what a back press is
    // for while the keyboard is up.
    //
    // The screen keeps its own handler, and with it stays outside the platform's
    // predictive back: the back press *asks* ("discard changes?"), and a question
    // has no preview to draw (#3301).
    ImeAwareBackHandler { guardedBack() }

    DiscardChangesDialogHost(
        visible = showDiscard,
        onDiscard = {
            showDiscard = false
            discardStarted = true
            vm.onIntent(TaskCreateIntent.Discard)
        },
        onKeepEditing = { showDiscard = false },
    )

    // The editor is on screen only while there is a draft to edit. Once the
    // person threw it away, the editor is replaced by the panel that says what
    // the cleanup is doing: an editor that still took edits would put the
    // thrown-away text back into the store, and a save would create the task the
    // person just discarded (#3380).
    if (!discardStarted && discardState is TaskCreateDiscardState.Idle) {
        TaskCreateEditorContent(
            model =
                taskCreateEditorModel(
                    state = state,
                    selectedProject = selectedProject,
                    now = now,
                    notificationsEnabled = notificationPermission.hasPermissions,
                ),
            onTitleChange = { vm.onIntent(TaskCreateIntent.TitleChanged(it)) },
            onDescriptionChange = { vm.onIntent(TaskCreateIntent.DescriptionChanged(it)) },
            callbacks =
                taskCreateEditorCallbacks(
                    onIntent = vm::onIntent,
                    onBack = guardedBack,
                    onShowSheet = sheets::show,
                    searchInternalLinks = { query -> searchTaskCreateInternalLinks(internalLinkRepo, query) },
                ).copy(
                    // The ways out of a refused notification: ask the system
                    // again, or open the app's notification settings. Which of
                    // them exists is the platform's knowledge, not the
                    // editor's.
                    onRequestNotificationPermission =
                        if (notificationPermission.hasPermissions) {
                            null
                        } else {
                            notificationPermission::requestPermissions
                        },
                    onOpenNotificationSettings =
                        if (notificationSettings.isSupported) {
                            notificationSettings::open
                        } else {
                            null
                        },
                    bottomBar = {
                        TaskSaveBar(
                            isEnabled = state.isSaveEnabled,
                            isLoading = state.isSaving,
                            // The save writes the draft, and the draft is fed by the
                            // fields' pushes: flush both before the write, or a save in
                            // the same frame as the last keystroke writes the text from
                            // before it.
                            onSaveClick = {
                                titleFlush.flush()
                                descriptionFlush.flush()
                                vm.onIntent(TaskCreateIntent.SaveClicked)
                            },
                        )
                    },
                ),
            titleSource = state.draft.titleSource,
            descriptionSource = state.draft.descriptionSource,
            titleFlush = titleFlush,
            descriptionFlush = descriptionFlush,
            now = now,
            titleError = titleError,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            sheets = sheets,
            // The capture case opens the keyboard by itself: the editor was opened to
            // take a title, and a tap to get the keyboard is a tap between the person
            // and the thing they came to do.
            //
            // A `draftKey` means a prepared draft — the agenda section, the agenda
            // multi-date and the calendar multi-date flows, each of which writes the
            // draft before opening the editor. Those keep the old behaviour: the focus
            // follows a tap. The rule is an invariant of today's callers rather than a
            // type, so if a capture flow ever needs its own draft key, the inference
            // has to be replaced by an explicit flag before that lands
            // (`docs/decisions/2026-11-16-quick-add-capture-path.md`).
            autoFocusTitle = draftKey == null,
        )
    } else {
        Box(
            modifier = Modifier.fillMaxSize(),
        ) {
            TaskCreateDiscardPanel(
                discardState = discardState,
                onRetry = { vm.onIntent(TaskCreateIntent.RetryDiscard) },
            )
            // The snackbar lives with the panel: the editor is off the screen in
            // this state, so a host inside it would have nothing to show the
            // failed cleanup and its retry in.
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

/**
 * What the create editor shows while the discarded draft is being deleted.
 *
 * The editor itself is not on screen: the person threw the draft away, and an
 * editor that still took edits would write the thrown-away text back into the
 * store — the very resurrection this cleanup exists to prevent (#3380). The
 * panel says what is happening, and a failed cleanup offers the retry that
 * clears the keys once more; the clears are idempotent.
 */
@Composable
private fun TaskCreateDiscardPanel(
    discardState: TaskCreateDiscardState,
    onRetry: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(24.dp)
                .testTag(TestTags.TASK_CREATE_DISCARD_PANEL),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text =
                when (discardState) {
                    is TaskCreateDiscardState.Failed -> discardState.message

                    TaskCreateDiscardState.Discarding,
                    TaskCreateDiscardState.Idle,
                    -> DISCARD_IN_PROGRESS_MESSAGE
                },
            style = MaterialTheme.typography.bodyLarge,
        )
        if (discardState is TaskCreateDiscardState.Failed) {
            Button(
                onClick = onRetry,
                modifier = Modifier.testTag(TestTags.TASK_CREATE_DISCARD_RETRY),
            ) {
                Text(DISCARD_RETRY_LABEL)
            }
        }
    }
}

@Composable
private fun DiscardChangesDialogHost(
    visible: Boolean,
    onDiscard: () -> Unit,
    onKeepEditing: () -> Unit,
) {
    if (visible) {
        DiscardChangesDialog(
            onDiscard = onDiscard,
            onKeepEditing = onKeepEditing,
        )
    }
}

/**
 * The label of the button that runs the discard cleanup again.
 *
 * The cleanup can fail — the store was down, the write was refused — and the
 * discarded draft is still in the store while it did. The editor stays open and
 * offers the retry, because the alternative is a discarded draft that the next
 * editor restores (#3380).
 */
private const val DISCARD_RETRY_LABEL = "Retry"

/**
 * What the panel says while the cleanup runs.
 *
 * The editor is not on screen in that state, so this is the only thing the
 * person sees — and it has to say that the editor is waiting for the store, not
 * that it is broken.
 */
private const val DISCARD_IN_PROGRESS_MESSAGE = "Discarding the draft…"

/**
 * What a Back press does on the create editor.
 */
internal enum class TaskCreateBackAction {
    /** The editor stays: the press asks for nothing and does nothing. */
    Ignore,

    /** The press asks whether the changes are thrown away. */
    ConfirmDiscard,

    /** The press leaves the editor. */
    NavigateBack,
}

/**
 * What a Back press does, given what the editor is doing.
 *
 * A Back press is ignored while the editor is on its way out ([isNavigatingBack]),
 * while a save is in flight ([isSaving]) and while the discard cleanup runs or
 * has failed ([discardState]).
 *
 * The cleanup is the case that matters: the discarded draft is still in the
 * store while the clear runs — and it is still there when the clear failed —
 * and an editor that closed over it would let the next editor restore the text
 * the person threw away (#3380). A failed cleanup is therefore a state the
 * editor cannot leave either: the only way out of it is the retry.
 */
internal fun taskCreateBackAction(
    isNavigatingBack: Boolean,
    isSaving: Boolean,
    discardState: TaskCreateDiscardState,
    isDirty: Boolean,
): TaskCreateBackAction =
    when {
        isNavigatingBack || isSaving || discardState !is TaskCreateDiscardState.Idle -> TaskCreateBackAction.Ignore
        isDirty -> TaskCreateBackAction.ConfirmDiscard
        else -> TaskCreateBackAction.NavigateBack
    }
