package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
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
    val projectsRepo: ProjectsRepository = koinInject()
    val internalLinkRepo: InternalLinkRepository = koinInject()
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

    // A failed discard keeps the editor open: the discarded draft is still in the
    // store, and an editor that closed over it would let the next editor restore
    // the text the person threw away (#3380). The snackbar offers the retry that
    // clears the keys once more — the clears are idempotent.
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

    // A pristine form is not an edit in progress: the red line appears once the
    // person has touched the draft or tried to save it, not on the first frame.
    // The disabled button already says what is missing, and a complaint before
    // the first keystroke reads as a screen that opened broken (UXF-12).
    //
    // The ViewModel recomputes this message on every edit and after a refused
    // save, and withholds it on the very first pass. Reading it from there is
    // how "after interaction" needs no second flag here — and how a
    // persistence failure, which is another message, does not arm this line.
    val titleError = state.error.takeIf { it == TaskTitleValidation.REQUIRED_MESSAGE }

    LaunchedEffect(state.error) {
        val message = state.error ?: return@LaunchedEffect
        if (message != TaskTitleValidation.REQUIRED_MESSAGE) {
            snackbarHostState.showSnackbar(message)
        }
    }

    val guardedBack: () -> Unit = {
        when (
            taskCreateBackAction(
                isNavigatingBack = isNavigatingBack,
                isSaving = state.isSaving,
                isDiscarding = discardState is TaskCreateDiscardState.Discarding,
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
            vm.onIntent(TaskCreateIntent.Discard)
        },
        onKeepEditing = { showDiscard = false },
    )

    TaskCreateEditorContent(
        model = taskCreateEditorModel(state = state, selectedProject = selectedProject, now = now),
        onTitleChange = { vm.onIntent(TaskCreateIntent.TitleChanged(it)) },
        onDescriptionChange = { vm.onIntent(TaskCreateIntent.DescriptionChanged(it)) },
        callbacks =
            taskCreateEditorCallbacks(
                onIntent = vm::onIntent,
                onBack = guardedBack,
                onShowSheet = sheets::show,
                searchInternalLinks = { query -> searchTaskCreateInternalLinks(internalLinkRepo, query) },
            ).copy(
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
 * The label of the snackbar action that runs the discard cleanup again.
 *
 * The cleanup can fail — the store was down, the write was refused — and the
 * discarded draft is still in the store while it did. The editor stays open and
 * offers the retry, because the alternative is a discarded draft that the next
 * editor restores (#3380).
 */
private const val DISCARD_RETRY_LABEL = "Retry"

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
 * while a save is in flight ([isSaving]) and while the discard cleanup runs
 * ([isDiscarding]).
 *
 * The cleanup is the case that matters: the discarded draft is still in the
 * store while the clear runs, and an editor that closed over it would let the
 * next editor restore the text the person threw away (#3380).
 */
internal fun taskCreateBackAction(
    isNavigatingBack: Boolean,
    isSaving: Boolean,
    isDiscarding: Boolean,
    isDirty: Boolean,
): TaskCreateBackAction =
    when {
        isNavigatingBack || isSaving || isDiscarding -> TaskCreateBackAction.Ignore
        isDirty -> TaskCreateBackAction.ConfirmDiscard
        else -> TaskCreateBackAction.NavigateBack
    }
