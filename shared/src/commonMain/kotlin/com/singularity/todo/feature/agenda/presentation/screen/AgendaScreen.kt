package com.singularity.todo.feature.agenda.presentation.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ui.Greeting
import com.singularity.todo.core.ui.GreetingLocalizer
import com.singularity.todo.core.ui.components.BlockedBulkCompletionDialog
import com.singularity.todo.core.ui.components.BlockedCompletionDialog
import com.singularity.todo.core.ui.components.CollectEvents
import com.singularity.todo.core.ui.components.TaggedSnackbarHost
import com.singularity.todo.core.ui.components.shareOutcomeMessage
import com.singularity.todo.core.ui.components.sheet.MultiDatePickerSheet
import com.singularity.todo.core.ui.onboarding.SpotlightContent
import com.singularity.todo.core.ui.onboarding.SpotlightOverlay
import com.singularity.todo.core.ui.onboarding.rememberSpotlightTour
import com.singularity.todo.core.ui.rememberAppResourceEnvironment
import com.singularity.todo.feature.agenda.domain.model.AgendaDefinition
import com.singularity.todo.feature.agenda.domain.model.AgendaIntent
import com.singularity.todo.feature.agenda.domain.model.AgendaUiEvent
import com.singularity.todo.feature.agenda.presentation.nav.AgendaNavigator
import com.singularity.todo.feature.agenda.presentation.nav.LocalAgendaNavigator
import com.singularity.todo.feature.agenda.presentation.state.AgendaUiState
import com.singularity.todo.feature.agenda.presentation.viewmodel.AgendaViewModel
import com.singularity.todo.feature.agenda.presentation.viewmodel.PendingDelete
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaSeedStore
import com.singularity.todo.feature.tasks.domain.logic.TaskSeriesPlanner
import com.singularity.todo.feature.tasks.presentation.model.TaskUi
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ResourceEnvironment
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * Root composable for the Agenda screen.
 *
 * Uses [koinViewModel] to obtain the [AgendaViewModel] scoped to this nav entry.
 * Navigation events are handled via [LocalAgendaNavigator] provided by the nav graph.
 *
 * @param definition The [AgendaDefinition] to evaluate and display.
 * @param isTodayTab True only for the Today tab; it alone gets the overdue section's
 *        auto-collapse and expand/collapse controls.
 * @param onBack When non-null, the agenda's own bar draws a back arrow. This is for an
 *        agenda embedded under a saved view's route, which owns the way out of its own graph.
 * @param overrideShell Whether the agenda's bar publishes its title and back arrow to the
 *        shell. Android uses this for the same embedded saved-view route; desktop already
 *        draws the bar itself.
 * @param modifier Compose modifier for the screen container.
 * @param contextMenuHost Slot for the task context menu: JVM right-click popup or
 *        Android long-press bottom sheet. Provided by the platform-specific
 *        [AgendaNavGraph][com.singularity.todo.feature.agenda.presentation.nav.AgendaNavGraph]
 *        implementation; defaults to a no-op (previews).
 */
@Composable
fun AgendaScreen(
    definition: AgendaDefinition,
    isTodayTab: Boolean = false,
    onBack: (() -> Unit)? = null,
    overrideShell: Boolean = false,
    modifier: Modifier = Modifier,
    contextMenuHost: @Composable (
        taskUi: TaskUi,
        offset: androidx.compose.ui.unit.DpOffset,
        onDismiss: () -> Unit,
        onIntent: (AgendaIntent) -> Unit,
    ) -> Unit = {
        _,
        _,
        _,
        _,
        ->
    },
) {
    val vm: AgendaViewModel =
        koinViewModel {
            parametersOf(definition, isTodayTab)
        }
    val state by vm.stateFlow.collectAsStateWithLifecycle()
    val pendingDelete by vm.pendingDelete.collectAsStateWithLifecycle()
    val countdownProgress by vm.countdownProgress.collectAsStateWithLifecycle()

    val navigator = LocalAgendaNavigator.current
    val seedStore: SavedAgendaSeedStore = koinInject()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val environment = rememberAppResourceEnvironment()

    val greeting = rememberGreetingText((state as? AgendaUiState.Loaded)?.greeting)

    // The date picker lives here rather than in `AgendaContent`: the content is
    // a previewable body, and the sheet is an interaction that ends in a
    // navigation — the screen's job, not the body's.
    var showMultiDatePicker by remember { mutableStateOf(false) }

    UndoSnackbar(
        pendingDelete = pendingDelete,
        snackbarHostState = snackbarHostState,
        onUndo = { vm.onIntent(AgendaIntent.UndoDeleteTapped) },
    )

    CollectEvents(vm.events) { event ->
        handleAgendaEvent(
            event = event,
            navigator = navigator,
            snackbarHostState = snackbarHostState,
            scope = scope,
            environment = environment,
        )
    }

    // Created here so the elements inside `AgendaContent` and the overlay below agree on
    // one registry; giving either side its own would leave the tour waiting forever for a
    // target that registers somewhere else.
    val tour = rememberSpotlightTour()

    Scaffold(
        snackbarHost = { TaggedSnackbarHost(snackbarHostState, countdownProgress = countdownProgress) },
        modifier = modifier,
    ) { paddingValues ->
        Box(modifier = Modifier.padding(paddingValues)) {
            AgendaContent(
                state = state,
                title = vm.title,
                greeting = greeting,
                onIntent = vm::onIntent,
                onSavedViewsClick = { navigator.openSavedAgendaList() },
                onMultiDateCreate = { showMultiDatePicker = true },
                onSaveCurrentClick = {
                    seedStore.setSeed(definition)
                    navigator.openSavedAgendaCreate(definition)
                },
                onBack = onBack,
                overrideShell = overrideShell,
                contextMenuHost = contextMenuHost,
                spotlightRegistry = tour.registry,
                modifier = Modifier,
            )

            // Outside `AgendaContent` but inside the same Box, so the scrim covers the
            // screen it is explaining and not only the part below the app bar.
            val stepIndex = tour.state.stepIndex
            if (stepIndex != null && stepIndex in SpotlightContent.STEPS.indices) {
                SpotlightOverlay(
                    state = tour.state,
                    step = SpotlightContent.STEPS[stepIndex],
                    stepPosition = stepIndex,
                    stepCount = SpotlightContent.STEPS.size,
                    onNext = tour::next,
                    onSkip = tour::skip,
                )
            }

            // A task with an unfinished prerequisite is not closed on the first
            // request. The dialog is drawn from the state, so it survives a
            // rotation instead of disappearing under the user's finger.
            BlockedCloseDialog(state = state, vm = vm)

            // The same question about a selection: a bulk close is a close,
            // so it asks too.
            BlockedBulkCloseDialog(state = state, vm = vm)

            if (showMultiDatePicker) {
                MultiDateTaskPicker(
                    today = vm.today,
                    onConfirm = { dates ->
                        showMultiDatePicker = false
                        vm.onIntent(AgendaIntent.CreateOnDates(dates))
                    },
                    onDismiss = { showMultiDatePicker = false },
                )
            }
        }
    }
}

/**
 * The greeting's words, said in the composition's own resource environment.
 *
 * The ViewModel picks the hour; the words are said here, because the language
 * the screen is drawn in is the composition's, and a read outside a composition
 * would read the process's locale instead. The words follow the language: a
 * screen that is still up when the language changes says the new ones.
 *
 * Its own composable so that [AgendaScreen] stays inside the complexity budget.
 */
@Composable
private fun rememberGreetingText(greeting: Greeting?): String {
    val localizer = koinInject<GreetingLocalizer>()
    val environment = rememberAppResourceEnvironment()
    val words by produceState("", greeting, environment) {
        value = greeting?.let { localizer.localize(it, environment) }.orEmpty()
    }
    return words
}

/**
 * The confirmation for closing a selection in which some tasks have unfinished
 * prerequisites.
 *
 * The bulk counterpart of [BlockedCloseDialog], and the same reason for being
 * a separate function: the screen's own length stays inside the complexity
 * budget.
 */
@Composable
private fun BlockedBulkCloseDialog(
    state: AgendaUiState,
    vm: AgendaViewModel,
) {
    val request = (state as? AgendaUiState.Loaded)?.pendingBlockedBulkClose ?: return
    BlockedBulkCompletionDialog(
        blockedTaskTitles = request.blockedTaskTitles,
        totalCount = request.taskIds.size,
        onConfirm = { vm.onIntent(AgendaIntent.ConfirmBlockedBulkClose) },
        onDismiss = { vm.onIntent(AgendaIntent.DismissBlockedBulkClose) },
    )
}

/**
 * What the agenda does with an event from its ViewModel.
 *
 * Its own function so that [AgendaScreen] stays inside the complexity budget:
 * the events are an interaction of their own, and inlining them pushed the
 * screen over.
 */
private fun handleAgendaEvent(
    event: AgendaUiEvent,
    navigator: AgendaNavigator,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    environment: ResourceEnvironment,
) {
    when (event) {
        is AgendaUiEvent.NavigateToTask -> {
            navigator.openTask(event.taskId)
        }

        is AgendaUiEvent.ShowTaskContextMenu -> {
            navigator.showTaskContextMenu(event.taskId)
        }

        is AgendaUiEvent.ExpandTask -> { /* expand handled by AgendaContent via routing state */ }

        is AgendaUiEvent.CreateInSection -> {
            navigator.openCreateInSection(event.sectionId)
        }

        is AgendaUiEvent.OpenCreateWithDates -> {
            navigator.openCreateWithDates(event.draftKey)
        }

        is AgendaUiEvent.NavigateToOverdue -> {
            navigator.openOverdue()
        }

        is AgendaUiEvent.ShowError -> {
            scope.launch {
                snackbarHostState.showSnackbar(event.message, duration = SnackbarDuration.Short)
            }
        }

        is AgendaUiEvent.ShareFinished -> {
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

        is AgendaUiEvent.BulkOperationDone -> {
            val message =
                if (event.error != null) {
                    "Failed to ${event.operation}: ${event.error}"
                } else {
                    "${event.count} task${if (event.count != 1) "s" else ""} ${event.operation}"
                }
            scope.launch {
                snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
            }
        }
    }
}

/**
 * The date picker for "a task on several days".
 *
 * Its own composable, so that [AgendaScreen] stays inside the complexity budget:
 * the picker is a whole interaction, and inlining it pushed the screen over.
 */
@Composable
private fun MultiDateTaskPicker(
    today: kotlinx.datetime.LocalDate,
    onConfirm: (Set<kotlinx.datetime.LocalDate>) -> Unit,
    onDismiss: () -> Unit,
) {
    MultiDatePickerSheet(
        initialDates = persistentSetOf(),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        today = today,
        maxDates = TaskSeriesPlanner.MAX_DATES,
    )
}

/**
 * The confirmation for closing a task whose prerequisites are still open.
 *
 * Extracted from [AgendaScreen] so the screen's own length stays inside the
 * complexity budget: the dialog is a whole interaction, and inlining it would
 * have pushed the screen over.
 */
@Composable
private fun BlockedCloseDialog(
    state: AgendaUiState,
    vm: AgendaViewModel,
) {
    val request = (state as? AgendaUiState.Loaded)?.pendingBlockedClose ?: return
    BlockedCompletionDialog(
        taskTitle = request.taskTitle,
        blockerTitles = request.blockerTitles,
        onConfirm = { vm.onIntent(AgendaIntent.ConfirmBlockedClose(request.taskId)) },
        onDismiss = { vm.onIntent(AgendaIntent.DismissBlockedClose) },
    )
}

/**
 * Shows the undo affordance while a delete is pending, and takes it down when the
 * pending delete clears.
 *
 * The ViewModel's window is the only clock here. Material 3 offers no custom
 * duration, so pairing `UNDO_WINDOW_MS` with `Short` or `Long` only ever gets the
 * two approximately right — and either direction is a broken promise: an affordance
 * that outlives the window offers an Undo that silently does nothing, and one that
 * dies early denies an undo the user was still entitled to. So the snackbar is
 * presented `Indefinite` and dismissed from here when the marker clears, which
 * happens when the window expires *or* a reversal succeeds.
 *
 * That is also what keeps the retry affordance real: a failed reversal leaves the
 * marker set, so the snackbar stays up and the user can try again.
 */
@Composable
private fun UndoSnackbar(
    pendingDelete: PendingDelete?,
    snackbarHostState: SnackbarHostState,
    onUndo: () -> Unit,
) {
    LaunchedEffect(pendingDelete) {
        val pending = pendingDelete
        if (pending == null) {
            // No `SnackbarHostState.dismiss()` at this Material3 version — the handle
            // is on the shown item. This resolves the pending `showSnackbar` as
            // Dismissed, so expiry is never mistaken for the user taking the offer.
            snackbarHostState.currentSnackbarData?.dismiss()
            return@LaunchedEffect
        }
        val result =
            snackbarHostState.showSnackbar(
                message = "\"${pending.label}\" deleted",
                actionLabel = "Undo",
                duration = SnackbarDuration.Indefinite,
            )
        if (result == SnackbarResult.ActionPerformed) onUndo()
    }
}
