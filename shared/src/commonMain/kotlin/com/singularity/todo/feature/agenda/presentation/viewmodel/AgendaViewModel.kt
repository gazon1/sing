package com.singularity.todo.feature.agenda.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.ReloadTrigger
import com.singularity.todo.core.coroutines.reloadOn
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.platform.localHourFlow
import com.singularity.todo.core.platform.todayAt
import com.singularity.todo.core.platform.todayFlow
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.Greeting
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.core.ui.components.CountdownStateMachine
import com.singularity.todo.feature.agenda.domain.logic.AgendaEvaluator
import com.singularity.todo.feature.agenda.domain.logic.AgendaPresets
import com.singularity.todo.feature.agenda.domain.logic.toDateRange
import com.singularity.todo.feature.agenda.domain.model.AgendaDefinition
import com.singularity.todo.feature.agenda.domain.model.AgendaIntent
import com.singularity.todo.feature.agenda.domain.model.AgendaUiEvent
import com.singularity.todo.feature.agenda.presentation.state.AgendaUiState
import com.singularity.todo.feature.tasks.domain.logic.Blocking
import com.singularity.todo.feature.tasks.domain.logic.TaskShareText
import com.singularity.todo.feature.tasks.domain.model.BlockedBulkCloseRequest
import com.singularity.todo.feature.tasks.domain.model.BlockedCloseRequest
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDraftKeys
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.model.TaskSeriesId
import com.singularity.todo.feature.tasks.domain.state.DueDateOption
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.usecase.BlockedTasksException
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

// 18 functions: one handler per intent — the house shape of this screen. The
// bulk-close path adds two of them (the question, and the confirmed close),
// and a handler per intent is what keeps the intents from growing a private
// helper each.

/**
 * ViewModel for the Agenda screen.
 *
 * Data flow:
 * 1. [deps.currentUser.scopedUserId] + [deps.clock.todayFlow()] → [flatMapLatest] → [watchTasks] with [TaskFilter.All]
 * 2. All tasks are evaluated against [definition] via [AgendaEvaluator.evaluate]
 * 3. [AgendaUiState.Loaded] → [state]
 * 4. One-shot events (task click → navigate) → [events]
 *
 * Both user switch and date change trigger re-evaluation.
 * [distinctUntilChanged] suppresses redundant evaluations when only the instant changes.
 *
 * @param deps Injected dependencies (task repository, current user, clock, logger).
 * @param definition The agenda definition to evaluate. In MR1 this does not change
 *        at runtime; future MRs will support switching definitions.
 * @param scope CoroutineScope for all coroutine work. Tests pass `this` (TestScope).
 */
@Suppress("TooManyFunctions")
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
class AgendaViewModel(
    private val deps: AgendaDeps,
    definition: AgendaDefinition,
    private val isTodayTab: Boolean = false,
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<AgendaUiState, AgendaIntent, AgendaUiEvent>(
        initialState = AgendaUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * The definition being evaluated — stable reference.
     *
     * Declared before the `init` block because that block's coroutine reads it.
     * Kotlin runs property initializers and `init` blocks in declaration order, so
     * a property declared after such an `init` is still null when the coroutine
     * body first runs. See `ProjectDetailViewModel.draftState` for the same
     * hazard, where it did fire as an NPE.
     */
    val definition: AgendaDefinition = definition

    /**
     * The delete of a task — and of a selection of tasks — with its reminders.
     *
     * The rules about what a delete may leave behind, and about which lock holds the
     * three writes together, belong to that sequence and not to the screen: see
     * [AgendaTaskDeletion].
     */
    private val deletion = AgendaTaskDeletion(deps)

    /**
     * Today, in the user's own time zone.
     *
     * The date picker in the top bar has to mark today, and a picker that
     * marked the host's day would be wrong for every user east or west of it.
     * The zone is the one the agenda itself resolves its dates in, so the two
     * cannot disagree about which day it is.
     */
    val today: kotlinx.datetime.LocalDate = todayAt(deps.clock, deps.timeZone.current())

    // ── Selection state ──────────────────────────────────────────────────────────
    //
    // Selection has no fields of its own. It lives in `AgendaUiState.Loaded`,
    // because that is what the screen renders, and it used to also live in a pair
    // of `MutableStateFlow`s with `updateSelectionState()` copying between them —
    // two writers for one value, bridged by hand, with nothing enforcing that a
    // fourth handler remembered to call the bridge.

    // ── Undo-delete state ────────────────────────────────────────────────────────

    /**
     * The item a delete is holding open for undo, or null when none is.
     *
     * Public because the screen's snackbar is driven by it and dismissed when it
     * clears — see `AgendaScreen`. This is the ADR's in-memory marker, not a second
     * copy of state the screen renders: nothing else reads it, and the undo window
     * is exactly as long as this is set.
     */
    private val _pendingDelete = MutableStateFlow<PendingDelete?>(null)
    val pendingDelete = _pendingDelete.asStateFlow()

    /** Drives the undo snackbar countdown. Uses [UNDO_WINDOW_MS] and tick counting for virtual-time test compatibility. */
    private val countdown =
        CountdownStateMachine(
            scope = scope,
            windowMs = UNDO_WINDOW_MS,
            onExpired = { _pendingDelete.value = null },
        )

    /** Exposes countdown progress to the screen's snackbar progress bar. */
    val countdownProgress: StateFlow<Float?> = countdown.progress

    /**
     * Identity of the pending-delete slot.
     *
     * The scope runs on `Dispatchers.Default` — a multi-threaded pool — so two
     * deletes dispatched in quick succession genuinely interleave, and the first
     * one's timer can still be live when the second claims the slot. Cancelling
     * the job is best-effort there; comparing generations is not.
     */
    private val undoSlot = AtomicInt(0)

    /**
     * Order in which deletes were *requested*, as opposed to the order they finished.
     *
     * Separate from [undoSlot] on purpose. [undoSlot] identifies who owns the single
     * undo affordance and is advanced only on success, so a failed delete cannot
     * evict a recoverable one. This one is advanced at dispatch time, so a delete
     * that finishes late knows it has been superseded and does not claim the slot.
     */
    private val deleteSequence = AtomicInt(0)

    /**
     * The greeting as the clock and the configured hours define it, right now.
     *
     * Three inputs, because the value depends on all three: the hour boundary the
     * user configured for the morning, the one for the afternoon, and the hour it is
     * — each observed rather than read once. [localHourFlow] re-emits at every hour
     * boundary, so a screen left open across noon follows it; the settings flows
     * re-emit on a change made in Settings, so the user does not have to leave the
     * agenda to see their own configuration.
     *
     * ## One writer, and it is the state builder
     * This flow is an *input* of the `combine` that produces every
     * [AgendaUiState.Loaded], so the greeting travels inside the emission that carries
     * it. It deliberately does not publish into the state on a path of its own: two
     * writers — one for the greeting, one for the task list — race across
     * `flatMapLatest`'s channel hop, and a list emission built from an earlier greeting
     * can land *after* the greeting did and revert the screen to the hour before the
     * boundary. Nothing repairs that until the next hour or the next settings change,
     * which is the defect this whole change exists to remove, made intermittent.
     *
     * A failed read degrades to no greeting. That is the promise the one-shot
     * computation made, kept: no greeting, never a stale one, and never an exception
     * escaping a collector nobody is watching.
     *
     * ## Why the flow carries the hour and not the words
     * The words come from the bundle, and the bundle is read in the composition's
     * resource environment — the language the app is actually in. A ViewModel that
     * read the bundle itself would read it in the process's locale, which is not
     * always the language the rest of the screen is drawn in, and the greeting would
     * be the one word on the screen said in the wrong language. So the ViewModel
     * picks the hour, and the screen says it. See `core/ui/Greeting.kt`.
     */
    private val greetingFlow: Flow<Greeting?> =
        combine(
            deps.greetingSettings.morningEndHour,
            deps.greetingSettings.afternoonEndHour,
            localHourFlow(deps.clock, deps.timeZone.current()),
        ) { morningEnd, afternoonEnd, hour ->
            val greeting: Greeting? =
                when {
                    hour < morningEnd -> Greeting.Morning
                    hour < afternoonEnd -> Greeting.Afternoon
                    else -> Greeting.Evening
                }
            greeting
        }.catch {
            // A failed read degrades to no greeting and ends the observation, as
            // the one-shot computation did: no greeting, never a stale one, never an
            // exception escaping a collector nobody is watching. Ending the flow is safe
            // here because it is an *input* of the combine that builds every `Loaded`:
            // `combine` keeps the last value of an input that has completed, so the
            // agenda's list keeps updating with "no greeting" attached.
            emit(null)
        }

    /**
     * The task list the current evaluation was made against.
     *
     * The confirmation needs to know which prerequisites are still open, and
     * answering that needs the tasks those prerequisites are. The evaluation
     * already had them, and it is the *same* list the "blocked" badge was
     * computed from — so the badge and the confirmation cannot disagree about
     * whether a task is blocked.
     */
    private val latestTasks = MutableStateFlow<List<Task>>(emptyList())

    /** Section ids the user explicitly set: value is collapsed state they chose. */
    private val manualSectionCollapse = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /**
     * The request to re-run the collection in [init] after a failure or a retry.
     *
     * The collection this triggers has to outlive a failure, or the retry has
     * nothing to restart — the trigger keeps the failure handling *inside* the
     * attempt it applies to, which is what [reloadOn] is for.
     */
    private val reloadTrigger = ReloadTrigger()

    init {
        scope.launch {
            // The failure handling sits INSIDE the trigger's branch, and that is the
            // whole difference between a retry that works and one that does not.
            //
            // A catch placed after this branch — on the trigger's own chain — ends
            // the collection it handled the exception in: the trigger's subscriber
            // is gone, and the Retry intent then bumps a trigger nobody is listening
            // to any more. The screen sits on the spinner for ever and the user's
            // second attempt does nothing.
            //
            // [reloadOn] keeps the handling inside the attempt it applies to: the
            // failure ends only this attempt, the cause is reported, the error state
            // is published and nothing is emitted, so the collector below — whose
            // input is a *loaded* agenda — never sees an error mistaken for one.
            // The trigger stays armed, and the next increment starts a fresh attempt.
            reloadOn(
                trigger = reloadTrigger,
                onFailure = { cause ->
                    // The collection stopped: a defect, not a user-actionable error, so the
                    // cause goes to the reporter as well as to the screen. The message alone
                    // would hide the throwable that explains why the agenda is empty.
                    val reported = cause.cause ?: cause
                    crashReporter.report(reported, AGENDA_LOAD_FAILED)
                    setState(AgendaUiState.Error(message = reported.toMessage("Could not load agenda")))
                },
            ) {
                todayFlow(deps.clock, deps.timeZone.current())
                    .flatMapLatest { today ->
                        // The projects are observed alongside the tasks: the row needs its
                        // project's name and colour, and the lookup includes closed projects
                        // so a badge never vanishes because the project was finished. The
                        // projects are resolved here — once per list build — and ride on the
                        // row item, so no row looks a project up.
                        // The greeting rides alongside the list instead of being copied
                        // into a Loaded that the list builds. `combine` re-emits when
                        // either side changes, so a greeting change republishes the
                        // *same* `sections` instance — nothing is re-evaluated and the
                        // selection survives — and a task change republishes with the
                        // greeting [_greeting] holds now. Copied at map time instead, a
                        // greeting computed between the map and the CAS below was
                        // overwritten by the older snapshot, and because the settings flow
                        // does not re-emit there was nothing left to correct it: the
                        // agenda kept the old greeting. Reading it as an input makes a
                        // settings change a *new emission*, so the state converges on the
                        // newest greeting whatever the interleaving.
                        combine(
                            deps.taskRepo
                                .observeByFilter(TaskFilter.All)
                                .distinctUntilChanged(), // skip recompute when task list unchanged
                            deps.projectsRepository.observeAllIncludingClosed(),
                            deps.dateGrouping.grouping.distinctUntilChanged(),
                        ) { tasks, projects, grouping -> Triple(tasks, projects, grouping) }
                            .onEach { (tasks, _, _) -> latestTasks.value = tasks }
                            .map { (tasks, projects, grouping) ->
                                val projectsById = projects.associateBy { it.id.value }
                                val grouped = definition.sections.any { it.groupBy != null }
                                AgendaUiState.Loaded(
                                    sections =
                                        AgendaEvaluator
                                            .evaluate(
                                                tasks,
                                                definition,
                                                today,
                                                deps.clock.now(),
                                                projectsById,
                                                grouping,
                                            ).toImmutableList(),
                                    today = today,
                                    isTodayAgenda = isTodayTab,
                                    greeting = null,
                                    dateGrouping = grouping.takeIf { grouped },
                                )
                            }.combine(greetingFlow) { loaded, greeting -> loaded.copy(greeting = greeting) }
                    }
            }.collect { fresh ->
                // Reconciliation goes through `updateState`, which is CAS-backed,
                // because this collector and the selection handlers both write and
                // the scope is multi-threaded. Reading `currentState` and then
                // `setState`-ing the result — which is what this used to do —
                // is a read-modify-write that can drop a concurrent selection.
                updateState { current ->
                    val previous = (current as? AgendaUiState.Loaded)?.selectedTaskIds ?: persistentSetOf()
                    // A task that has left the agenda — completed or deleted
                    // elsewhere — must not stay selected: the id would otherwise
                    // ride along into a later bulk delete.
                    val kept = previous.intersect(fresh.taskIds()).toImmutableSet()
                    val manual = manualSectionCollapse.value
                    val sectionIds = fresh.sections.map { it.id }.toSet()
                    val autoOverdueCollapsed = shouldAutoCollapseOverdue(fresh)
                    val collapsed =
                        fresh.sections
                            .filter { section ->
                                manual[section.id]
                                    ?: (section.id == AgendaPresets.OVERDUE_SECTION_ID && autoOverdueCollapsed)
                            }.map { it.id }
                            .toSet()
                            .intersect(sectionIds)
                            .toImmutableSet()
                    fresh.copy(
                        isSelectionMode = kept.isNotEmpty(),
                        selectedTaskIds = kept,
                        collapsedSectionIds = collapsed,
                    )
                }
            }
        }
    }

    private fun AgendaUiState.Loaded.taskIds(): Set<TaskId> =
        sections.flatMapTo(mutableSetOf()) { section -> section.tasks.map { it.task.id } }

    private fun shouldAutoCollapseOverdue(loaded: AgendaUiState.Loaded): Boolean {
        if (!loaded.isTodayAgenda) return false
        val overdue = loaded.sections.firstOrNull { it.id == AgendaPresets.OVERDUE_SECTION_ID } ?: return false
        val count = overdue.badge ?: overdue.tasks.size
        return count >= AgendaPresets.LARGE_OVERDUE_THRESHOLD
    }

    private fun toggleSection(sectionId: String) {
        val loaded = currentState as? AgendaUiState.Loaded ?: return
        if (loaded.sections.none { it.id == sectionId }) return
        val nowCollapsed = sectionId !in loaded.collapsedSectionIds
        manualSectionCollapse.value = manualSectionCollapse.value + (sectionId to nowCollapsed)
        updateState { current ->
            val state = current as? AgendaUiState.Loaded ?: return@updateState current
            val collapsed =
                if (nowCollapsed) {
                    state.collapsedSectionIds + sectionId
                } else {
                    state.collapsedSectionIds - sectionId
                }
            state.copy(collapsedSectionIds = collapsed.toImmutableSet())
        }
    }

    /** Title derived from the definition, for the Slot API. */
    val title: String get() = definition.title

    /**
     * Processes a user [AgendaIntent].
     *
     * The three repository mutations below discard their `Result`, and [AgendaUiEvent] has no
     * error variant to route a failure into — so they report and keep the previous behaviour
     * (nothing visible happens). Adding a user-visible error here means adding an event and
     * handling it in the screen; that is a product change, deliberately not smuggled in with a
     * reliability fix. A *thrown* failure on these paths — including from [emit] on a closed
     * event channel — reaches `BackgroundFailureHandler` via the scope instead.
     */
    @Suppress("CyclomaticComplexMethod") // 14 intents is intentional; extract when this grows further
    override fun onIntent(intent: AgendaIntent) {
        when (intent) {
            is AgendaIntent.TaskClicked -> {
                with(intent) {
                    if ((currentState as? AgendaUiState.Loaded)?.isSelectionMode == true) {
                        scope.launch { updateSelection(selectedIds(), toggled = taskId) }
                    } else {
                        scope.launch { emit(AgendaUiEvent.NavigateToTask(taskId)) }
                    }
                }
            }

            is AgendaIntent.TaskCheckClicked -> {
                with(intent) {
                    scope.launch { handleTaskCheckClicked(taskId) }
                }
            }

            is AgendaIntent.ConfirmBlockedClose -> {
                with(intent) {
                    scope.launch {
                        val request = (currentState as? AgendaUiState.Loaded)?.pendingBlockedClose
                        if (request == null || request.taskId != taskId) return@launch
                        setBlockedClose(null)
                        deps.taskRepo
                            .complete(taskId, force = true)
                            .onFailure { report(it, TOGGLE_COMPLETE_FAILED, "Could not update task") }
                    }
                }
            }

            is AgendaIntent.DismissBlockedClose -> {
                setBlockedClose(null)
            }

            is AgendaIntent.ConfirmBlockedBulkClose -> {
                scope.launch { handleConfirmedBulkClose() }
            }

            is AgendaIntent.DismissBlockedBulkClose -> {
                setBlockedBulkClose(null)
            }

            is AgendaIntent.TaskLongClicked -> {
                with(intent) {
                    if ((currentState as? AgendaUiState.Loaded)?.isSelectionMode == true) {
                        // Already in selection mode — ignore long-press, click handles selection.
                    } else {
                        scope.launch { updateSelection(setOf(taskId)) }
                    }
                }
            }

            is AgendaIntent.TaskPinClicked -> {
                with(intent) {
                    scope.launch {
                        deps.taskRepo
                            .togglePinned(taskId)
                            .onFailure { report(it, TOGGLE_PINNED_FAILED, "Could not update task") }
                    }
                }
            }

            is AgendaIntent.TaskDeleteClicked -> {
                with(intent) {
                    scope.launch { handleTaskDelete(intent.taskId) }
                }
            }

            is AgendaIntent.UndoDeleteTapped -> {
                scope.launch { handleUndoDeleteTapped() }
            }

            is AgendaIntent.TaskExpandClicked -> {
                with(intent) {
                    scope.launch { emit(AgendaUiEvent.ExpandTask(taskId)) }
                }
            }

            is AgendaIntent.TaskShareClicked -> {
                with(intent) {
                    scope.launch { handleTaskShare(taskId) }
                }
            }

            is AgendaIntent.CreateInSection -> {
                with(intent) {
                    scope.launch { handleCreateInSection(intent.sectionId) }
                }
            }

            is AgendaIntent.CreateOnDates -> {
                with(intent) {
                    scope.launch { handleCreateOnDates(intent.dates) }
                }
            }

            is AgendaIntent.SetDateGrouping -> {
                with(intent) {
                    scope.launch { deps.dateGrouping.setGrouping(grouping) }
                }
            }

            is AgendaIntent.EnterSelectionMode -> {
                with(intent) {
                    scope.launch { updateSelection(setOf(taskId)) }
                }
            }

            is AgendaIntent.ToggleSelection -> {
                with(intent) {
                    scope.launch { updateSelection(selectedIds(), toggled = taskId) }
                }
            }

            is AgendaIntent.ExitSelectionMode -> {
                with(intent) {
                    updateSelection(emptySet())
                }
            }

            is AgendaIntent.DeleteSelected -> {
                with(intent) {
                    scope.launch { handleBulkDelete() }
                }
            }

            is AgendaIntent.CompleteSelected -> {
                with(intent) {
                    scope.launch { handleBulkComplete() }
                }
            }

            is AgendaIntent.MergeSelectedSeries -> {
                with(intent) {
                    scope.launch { handleMergeSeries() }
                }
            }

            is AgendaIntent.Retry -> {
                setState(AgendaUiState.Loading)
                reloadTrigger.reload()
            }

            is AgendaIntent.ToggleSection -> {
                with(intent) {
                    toggleSection(sectionId)
                }
            }

            is AgendaIntent.OpenOverdue -> {
                with(intent) {
                    scope.launch { emit(AgendaUiEvent.NavigateToOverdue) }
                }
            }
        }
    }

    // ── Blocked-completion confirmation ─────────────────────────────────────────

    // The checkbox on an agenda row.
    //
    // The write decides whether a close is allowed: it refuses while a
    // prerequisite is open, and the refusal is part of the statement rather
    // than a check that runs before it. The user is asked only when the write
    // says no.
    private suspend fun handleTaskCheckClicked(taskId: TaskId) {
        val task = latestTasks.value.firstOrNull { it.id == taskId }
        if (task != null && task.completedAt == null) {
            val completed =
                deps.taskRepo.complete(taskId).getOrElse {
                    report(it, TOGGLE_COMPLETE_FAILED, "Could not update task")
                    return
                }
            if (!completed) {
                val blockers = Blocking.activeBlockers(task, latestTasks.value)
                if (blockers.isEmpty()) {
                    // The write refused but the list says nothing is in the way —
                    // the two disagree, so nothing is claimed.
                    report(
                        IllegalStateException("The completion was refused and no blocker is known"),
                        TOGGLE_COMPLETE_FAILED,
                        "Could not update task",
                    )
                    return
                }
                setBlockedClose(
                    BlockedCloseRequest(
                        taskId = task.id,
                        taskTitle = task.title,
                        blockerTitles = blockers.map { it.title }.toImmutableList(),
                    ),
                )
            }
            return
        }
        // Taking a task back into work is never gated — and it brings its
        // project back with it when that project was closed.
        deps.completion
            .reopen(taskId)
            .onFailure { report(it, TOGGLE_COMPLETE_FAILED, "Could not update task") }
    }

    /**
     * Publishes the confirmation for a task that cannot be closed without a
     * question — or closes it, when there is no confirmation pending.
     *
     * State, not an event: the dialog has to survive a rotation, and a one-shot
     * event is gone by the time the screen comes back.
     */
    private fun setBlockedClose(request: BlockedCloseRequest?) =
        updateState { current ->
            val loaded = current as? AgendaUiState.Loaded ?: return@updateState current
            loaded.copy(pendingBlockedClose = request)
        }

    /**
     * Publishes the confirmation for a selection that cannot be closed without a
     * question — or closes it, when there is no confirmation pending.
     *
     * The bulk counterpart of [setBlockedClose]: the same question, asked about
     * a selection. It is state, not an event, for the same reason.
     */
    private fun setBlockedBulkClose(request: BlockedBulkCloseRequest?) =
        updateState { current ->
            val loaded = current as? AgendaUiState.Loaded ?: return@updateState current
            loaded.copy(pendingBlockedBulkClose = request)
        }

    // ── Selection handlers ──────────────────────────────────────────────────────

    //
    // Every one of these is a single `updateState`, so the selection has exactly one
    // home and one writer path. They used to write a pair of `MutableStateFlow`s and
    // then call `updateSelectionState()` to copy them into the state — so each handler
    // had to remember the second step, and nothing enforced that a new one would.

    /** The ids currently selected, read from the single state. */
    private fun selectedIds(): Set<TaskId> = (currentState as? AgendaUiState.Loaded)?.selectedTaskIds ?: emptySet()

    /**
     * Write the selection and derive the mode from it.
     *
     * One function for the three selection gestures, because the flag and the set
     * are one thing: the mode is on exactly while something is selected. Three
     * handlers each remembered to set both, and the third one that did not would
     * have left a selection the action row could not act on.
     *
     * @param ids The selection to write.
     * @param toggled A task to add to [ids] or take out of it, when the gesture is
     *   a tap on one row rather than a wholesale replacement. Deselecting the last
     *   task leaves selection mode, because the action row and the per-row
     *   checkbox are both driven by that flag.
     */
    private fun updateSelection(
        ids: Set<TaskId>,
        toggled: TaskId? = null,
    ) = updateState { current ->
        val loaded = current as? AgendaUiState.Loaded ?: return@updateState current
        val next =
            when {
                toggled == null -> ids
                toggled in ids -> ids - toggled
                else -> ids + toggled
            }
        loaded.copy(
            isSelectionMode = next.isNotEmpty(),
            selectedTaskIds = next.toImmutableSet(),
        )
    }

    /**
     * Merges the two series the selection spans.
     *
     * The selection has to span exactly two series: one series is already one
     * piece of work, and three series is a question this action does not answer.
     * The series of the first selected row keeps the identity — its id and what
     * it says about the work — and the other one joins it.
     */
    private suspend fun handleMergeSeries() {
        val ids = selectedIds()
        if (ids.isEmpty()) return

        val seriesIds = selectedSeriesIds(ids)
        if (seriesIds.size != 2) {
            emit(
                AgendaUiEvent.BulkOperationDone(
                    count = 0,
                    operation = "merged",
                    error = "Выберите две серии, чтобы объединить их",
                ),
            )
            return
        }

        val result = deps.mergeSeries(seriesIds.first(), seriesIds.last())
        updateSelection(emptySet())

        result.fold(
            onSuccess = {
                emit(AgendaUiEvent.BulkOperationDone(count = ids.size, operation = "merged"))
            },
            onFailure = { error ->
                crashReporter.report(error, BULK_MERGE_FAILED)
                emit(
                    AgendaUiEvent.BulkOperationDone(
                        count = 0,
                        operation = "merged",
                        error = error.message,
                    ),
                )
            },
        )
    }

    /** The series the selected rows belong to, in the order they were selected. */
    private fun selectedSeriesIds(ids: Set<TaskId>): List<TaskSeriesId> {
        val rows =
            (currentState as? AgendaUiState.Loaded)
                ?.sections
                ?.flatMap { it.tasks }
                .orEmpty()
        return ids.mapNotNull { id -> rows.firstOrNull { it.task.id == id }?.task?.seriesId }.distinct()
    }

    /**
     * Delete all selected tasks via soft-delete, then offer a single Undo that
     * restores every one of them. Exits selection mode on completion.
     *
     * The reminders of the selected tasks go with them, exactly as one task's do:
     * a soft delete touches the task row and nothing else, so the reminders of a
     * deleted task would stay in the table — armed, deliverable, and attached to a
     * task the user can no longer see in the active lists.
     *
     * The cleanup and the delete are one critical section under the shared
     * [com.singularity.todo.feature.reminders.ReminderMutationCoordinator], for the
     * same reason the single delete is: a reminder created for a task that is still
     * active — by the reminder sheet, by a calendar sync — must not land between the
     * cleanup and the delete and outlive the task. The shared cleanup takes that lock
     * once, for the whole batch — this screen must not take it itself.
     */
    private suspend fun handleBulkDelete() {
        val ids = selectedIds().toList()
        if (ids.isEmpty()) return

        val outcome = deletion.bulkDelete(ids)
        if (outcome is AgendaDeleteOutcome.Failed) {
            crashReporter.report(outcome.error, outcome.label)
            emit(
                AgendaUiEvent.BulkOperationDone(
                    count = 0,
                    operation = "deleted",
                    error = outcome.message,
                ),
            )
            return
        }

        updateSelection(emptySet())

        // Offer a single undo covering all deleted tasks.
        val generation = undoSlot.incrementAndFetch()
        _pendingDelete.value = PendingDelete(ids, "${ids.size} task${if (ids.size != 1) "s" else ""}")
        countdown.start { undoSlot.load() == generation }
    }

    /**
     * Complete all selected tasks via [TaskMutationsUseCase.bulkComplete].
     * Exits selection mode on completion.
     */
    private suspend fun handleBulkComplete() {
        val ids = selectedIds().toList()
        if (ids.isEmpty()) return

        val result = deps.taskMutations.bulkComplete(ids)
        result.fold(
            onSuccess = {
                updateSelection(emptySet())
                emit(AgendaUiEvent.BulkOperationDone(count = ids.size, operation = "completed"))
            },
            onFailure = { error ->
                if (error is BlockedTasksException) {
                    // The same question the single close asks, asked about the
                    // selection. Nothing was written, so the selection stays
                    // where it was and the user's answer decides.
                    val blocked = error.blockedTaskIds.toList()
                    setBlockedBulkClose(
                        BlockedBulkCloseRequest(
                            taskIds = ids,
                            blockedTaskIds = blocked,
                            blockedTaskTitles =
                                blocked
                                    .mapNotNull { id ->
                                        latestTasks.value.firstOrNull { it.id == id }?.title
                                    }.toImmutableList(),
                        ),
                    )
                } else {
                    crashReporter.report(error, BULK_COMPLETE_FAILED)
                    updateSelection(emptySet())
                    emit(AgendaUiEvent.BulkOperationDone(count = 0, operation = "completed", error = error.message))
                }
            },
        )
    }

    /**
     * Closes the selection after the user confirmed it, prerequisites and all.
     *
     * The confirmed path is the only one that writes: the refusal left the
     * selection untouched, and the answer says the user meant it.
     */
    private suspend fun handleConfirmedBulkClose() {
        val request = (currentState as? AgendaUiState.Loaded)?.pendingBlockedBulkClose ?: return
        setBlockedBulkClose(null)
        val ids = request.taskIds
        if (ids.isEmpty()) return
        deps.taskMutations
            .bulkComplete(ids, force = true)
            .onSuccess {
                updateSelection(emptySet())
                emit(AgendaUiEvent.BulkOperationDone(count = ids.size, operation = "completed"))
            }.onFailure { error ->
                crashReporter.report(error, BULK_COMPLETE_FAILED)
                emit(AgendaUiEvent.BulkOperationDone(count = 0, operation = "completed", error = error.message))
            }
    }

    // ── Undo-delete handlers ────────────────────────────────────────────────────

    /**
     * Soft-deletes a task, then offers an undo for as long as [_pendingDelete] holds
     * the entry.
     *
     * The affordance *is* the marker, not an event: the screen renders it by
     * watching [pendingDelete] and dismisses it when the marker clears. An
     * `UndoDelete` event carrying the same id and title existed alongside it and was
     * collected into an empty branch — two channels for one fact, one of them dead
     * from the day it was written.
     *
     * ## What this used to do
     *
     * It announced a delete it never issued. `taskRepo.softDelete` appeared nowhere
     * in this class, so tapping delete produced a snackbar saying `"X" deleted`
     * while the task stayed live, kept its reminders, and could still be restored
     * by an Undo that called `restore` against a row that was never archived.
     * `AgendaDeps` carried `reminderScheduler` and `currentUser` documented as
     * being for exactly this call, and neither was referenced.
     *
     * ## Order
     *
     * The reminders go first, and the task goes with them: the alarm is stopped,
     * the reminder rows are deleted, and only then does the task leave the active
     * lists. An **unconfirmed** cancellation does not abort the delete: the rows are
     * deleted anyway, because a leftover alarm that finds no row has nothing to
     * deliver. A failed deletion of the rows does abort it — the rows are what make a
     * leftover alarm harmless, so a task that is gone while its rows are still there is
     * a reminder the user can neither see nor remove.
     *
     * The reverse cannot be compensated for: `cancelByTask` hands back no
     * `Reminder` spec, so a delete that fails after a successful cancellation leaves
     * the task without its reminder. That is the accepted trade; a lost reminder is
     * recoverable, a zombie reminder for a deleted task is not.
     *
     * The whole sequence is one critical section under
     * [com.singularity.todo.feature.reminders.ReminderMutationCoordinator]:
     * the cleanup and the task write happen together, so a calendar sync cannot slip
     * a reminder for this task in between them, and so the delete cannot interleave
     * with a sync that is moving this task's reminders right now. The shared cleanup
     * takes that lock — once, for the cleanup and the write — and releases it before
     * the offer below, so nothing that reports to the UI runs while it is held.
     */
    private fun handleTaskDelete(taskId: TaskId) {
        // Find the task title from the current state for the snackbar label.
        val taskTitle = findTaskTitle(taskId)
        // Claim the *request* order up front. Two deletes dispatched in quick
        // succession genuinely interleave on Dispatchers.Default, so the one that
        // reaches the repository last is not necessarily the one the user asked for
        // last — and the newer request is the one whose undo they are looking at.
        val request = deleteSequence.incrementAndFetch()

        scope.launch {
            val outcome = deletion.delete(taskId)
            if (outcome is AgendaDeleteOutcome.Failed) {
                report(outcome.error, outcome.label, outcome.message)
                return@launch
            }

            // Superseded while in flight: the task is genuinely deleted, but a newer
            // request owns the single affordance and this one does not compete for it.
            if (deleteSequence.load() != request) return@launch

            // Claimed only now — a failed delete must not evict a good pending undo.
            val generation = undoSlot.incrementAndFetch()
            _pendingDelete.value = PendingDelete(listOf(taskId), taskTitle)
            countdown.start { undoSlot.load() == generation }
        }
    }

    /**
     * Restores the item held by [_pendingDelete].
     *
     * The marker is cleared **only on success**, and the timer is left running
     * until then. A failed reversal must leave the offer addressable: clearing the
     * pending slot before knowing the write worked removes the only recovery path
     * at the exact moment the user needs it, and dismisses the snackbar with it, so
     * the failure becomes invisible. See `delete-safety-feedback` Phase 1 and #78.
     *
     * `restore` re-uses the original id, so a repeated attempt is safe rather than
     * impossible — the timer bounds how long the offer stays up.
     */
    private fun handleUndoDeleteTapped() =
        scope.launch {
            val pending = _pendingDelete.value ?: return@launch
            var failed = false
            pending.taskIds.forEach { id ->
                deps.taskRepo
                    .restore(id)
                    .onFailure {
                        failed = true
                        report(it, RESTORE_FAILED, "Could not restore")
                    }
            }
            if (!failed) {
                countdown.cancel()
                _pendingDelete.value = null
            }
        }

    /** Reports a failure to the crash reporter and to the user. */
    private suspend fun report(
        error: Throwable,
        label: String,
        message: String,
    ) {
        crashReporter.report(error, label)
        emit(AgendaUiEvent.ShowError(message))
    }

    /**
     * Hands the task's own text to the platform's share.
     *
     * The text is read from the task, not from the row on the screen: the row carries
     * a title and little else, and a share built from it would leave the description
     * behind — the very text the user wrote.
     *
     * What came back is reported as it is. The app knows the platform took the text;
     * it does not know that any receiving app ever delivered it, so it does not say so.
     */
    @Suppress("TooGenericExceptionCaught") // any failure of the repository is a share that did not happen
    private suspend fun handleTaskShare(taskId: TaskId) {
        val task =
            try {
                deps.taskRepo.get(taskId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report(failure, SHARE_FAILED, "Could not share the task")
                return
            }
        if (task == null) {
            emit(AgendaUiEvent.ShowError("The task is no longer there"))
            return
        }
        val outcome = deps.sharePort.shareText(task.title, TaskShareText.of(task))
        emit(AgendaUiEvent.ShareFinished(outcome))
    }

    private fun findTaskTitle(taskId: TaskId): String {
        val loaded = currentState as? AgendaUiState.Loaded ?: return "Task"
        for (section in loaded.sections) {
            for (row in section.tasks) {
                if (row.task.id == taskId) return row.task.title.ifEmpty { "Task" }
            }
        }
        return "Task"
    }

    private suspend fun handleCreateInSection(sectionId: String) {
        // The rendered section comes first: a section with `groupBy` is
        // generated by the evaluator for one date, and it is not in the
        // definition. Reading the definition alone would leave the '+' of every
        // date header silently doing nothing.
        val sectionPrefill =
            (currentState as? AgendaUiState.Loaded)
                ?.sections
                ?.firstOrNull { it.id == sectionId }
                ?.prefill
                ?: definition.sections.find { it.effectiveId == sectionId }?.prefill
                ?: return

        // A bucket resolves against *today*, not against the day the definition
        // was written. The presets used to carry hardcoded LocalDates, which
        // meant tapping '+' in the Today section on any other day prefilled that
        // one date — a saved view is a template, not a snapshot of a day.
        // `todayAt` requires the zone explicitly (#91). It used to default to the
        // host's, which made a saved view resolve 'today' differently on two machines
        // with the same fake clock — a template that is not reproducible.
        val resolvedDue =
            sectionPrefill.dueDate
                ?: sectionPrefill.relativeDueDate
                    ?.toDateRange(todayAt(deps.clock, deps.timeZone.current()))
                    ?.from

        // Build a TaskDraft from the section prefill
        val draft =
            TaskDraft(
                // The prefill's title comes from outside the field, so the field never produced it.
                title = FieldOwnedText.empty().seeded(sectionPrefill.title ?: ""),
                dueDate =
                    resolvedDue?.let { DueDateOption.Custom(it, it.toString()) }
                        ?: DueDateOption.None,
            )

        // Save to DraftStore under the section's key. The key is built in one
        // place — TaskDraftKeys — so the navigator that points the editor at it
        // cannot name a different draft.
        val key = TaskDraftKeys.agendaSection(sectionId)
        deps.draftStore.save(key, draft, TaskDraft.serializer())

        emit(AgendaUiEvent.CreateInSection(sectionId))
    }

    /**
     * Writes the picked days into a draft and asks for the editor.
     *
     * The draft is the channel: the agenda does not create the task, and the
     * editor does not know where the days came from. Writing a draft and
     * pointing the editor at it means the task is created by exactly the same
     * code as a task created from the calendar.
     */
    private suspend fun handleCreateOnDates(dates: Set<kotlinx.datetime.LocalDate>) {
        val sorted = dates.sorted()
        if (sorted.isEmpty()) return
        val primary = sorted.first()
        val draft =
            TaskDraft(
                dueDate = DueDateOption.Custom(primary, primary.toString()),
                extraDueDates = sorted.drop(1),
            )
        val key = TaskDraftKeys.AGENDA_MULTI_DATE
        deps.draftStore.save(key, draft, TaskDraft.serializer())
        emit(AgendaUiEvent.OpenCreateWithDates(key))
    }

    companion object {
        /**
         * Ten-second undo window — the same lifetime the detail screen's undo
         * offer has.
         *
         * The window used to be five seconds, and it was shorter than the tap
         * that answers it: on a loaded host a single Maestro tap costs three to
         * nine seconds (ADR `2026-11-26-the-undo-offer-outlives-the-tap.md`),
         * so the offer was gone before the tap arrived and the tap landed on
         * whatever the snackbar had been covering. The detail screen's offer
         * was raised to ten seconds for exactly that reason; the agenda's own
         * offer was left at five, and the swipe-to-delete flow
         * (`Maestro/flows/tasks/10-swipe-delete-undo.yaml`) kept failing on
         * the undo step — the row was deleted and never came back, because
         * nobody could press a button that had already expired.
         *
         * The offer is an answer, not a notice: the same decision that gave the
         * detail screen ten seconds gives the agenda ten seconds.
         */
        const val UNDO_WINDOW_MS = 10_000L

        // Machine-shaped grouping keys — these leave the device.
        private const val AGENDA_LOAD_FAILED = "agenda.load_failed"
        private const val TOGGLE_COMPLETE_FAILED = "agenda.toggle_complete_failed"
        private const val TOGGLE_PINNED_FAILED = "agenda.toggle_pinned_failed"
        private const val RESTORE_FAILED = "agenda.restore_failed"
        private const val BULK_MERGE_FAILED = "agenda.bulk_merge_failed"
        private const val BULK_COMPLETE_FAILED = "agenda.bulk_complete_failed"
        private const val SHARE_FAILED = "agenda.share_failed"
    }
}

/**
 * One or more tasks that have been soft-deleted and are pending an undo window.
 *
 * @param taskIds The deleted task ids (one for a single delete, many for a bulk delete).
 * @param label Short label for the snackbar.
 */
data class PendingDelete(val taskIds: List<TaskId>, val label: String)
