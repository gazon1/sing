package com.singularity.todo.feature.tasks.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.ids.ProposalId
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.core.ui.featureSlot.combineStates
import com.singularity.todo.feature.agenda.SavedAgendaViewId
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.presentation.ProposalDecisionStyles
import com.singularity.todo.feature.proposals.presentation.ProposalDecisions
import com.singularity.todo.feature.proposals.presentation.ProposalErrorSink
import com.singularity.todo.feature.tasks.domain.logic.TaskShareText
import com.singularity.todo.feature.tasks.domain.model.BlockedCloseRequest
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskDetailDeps
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.FirstRun
import com.singularity.todo.feature.tasks.domain.state.FirstRunResolver
import com.singularity.todo.feature.tasks.domain.state.TaskDetailExtras
import com.singularity.todo.feature.tasks.domain.state.TaskDetailIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDetailUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskTimeSlotIntent
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUi
import com.singularity.todo.feature.tasks.presentation.state.TaskDetailUiState
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskAiSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskBacklinksCollector
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskBacklinksState
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskChildrenSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskChildrenState
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskCompletionSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskEntitySlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskEntityState
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskLifecycleSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskLinkPreviewSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskLogbookCollector
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskLogbookState
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskProposalsCollector
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskRemindersSlot
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskRemindersState
import com.singularity.todo.feature.timetracking.domain.model.TaskTimeSlotState
import com.singularity.todo.feature.timetracking.presentation.slot.TaskTimeSlot
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Task detail screen — the coordinator for the task's slots.
 *
 * Assembles the screen state from one flow per slot and routes every intent to the slot
 * that owns it. The heavy lifting lives in the slots; this class owns only the task
 * subscription, the merge, and the event bus.
 *
 * ## The task subscription
 *
 * One subscription to [TaskRepository][com.singularity.todo.feature.tasks.domain.port.TaskRepository.observe]
 * feeds every slot through a shared [taskFlow]. The write into it happens in a `collect`
 * block, not inside a `combine` or `flatMapLatest` transform, and the draft is seeded there
 * too — once per task change rather than once per unrelated child update.
 *
 * That is the **only** list this screen reads. It used to also collect every task of the
 * profile, so the completion guard could pick a task's blockers out of that list; on a 50k
 * dataset that read materialised the whole profile, its tags and its edges on a 192 MiB
 * heap, and the detail screen never got to render. The guard now asks the repository for
 * the open prerequisites of the one task it is closing.
 *
 * ## What the merge covers
 *
 * Six inputs: the task row, the draft, entity metadata, child collections, reminders, and
 * backlinks. Completion, lifecycle, and AI state are intentionally absent — none of them
 * appear in [TaskDetailUi], so folding them in would recompute the whole screen on a
 * delete or an AI request for no visible change.
 *
 * The intent `when` below is exhaustive over [TaskDetailIntent.Domain]; adding a variant
 * without routing it is a compile error, which is the property that keeps this file from
 * becoming the 30-branch `when` it replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskDetailCoordinator(
    private val deps: TaskDetailDeps,
    private val taskId: TaskId,
    /**
     * The saved agenda view the task was opened from, when there was one.
     *
     * It is what a reminder set on this task points back to, so it has to reach the
     * place where the reminder is written.
     */
    private val sourceViewId: SavedAgendaViewId? = null,
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
    /**
     * The writer that owns the writes that must outlive this screen.
     *
     * The draft is flushed by the disposal that destroys this screen, so the write it
     * starts cannot belong to the screen's scope: it would be cancelled with the
     * entry it is supposed to save (#3292). The writer's own scope owns it instead.
     *
     * Required, and not defaulted: a default would build a writer here that nothing
     * owns and nobody cancels, and the ownership of that scope would be invisible at
     * every other place that constructs a coordinator.
     */
    writer: TaskDraftWriter,
) : MviViewModel<TaskDetailUiState, TaskDetailIntent.Domain, TaskDetailUiEvent>(
        initialState = TaskDetailUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    private val loadable = MutableStateFlow<Task?>(null)
    private val taskFlow: StateFlow<Task?> = loadable.asStateFlow()
    private val retryVersion = MutableStateFlow(0)

    /**
     * A close that was refused until the user confirms it.
     *
     * State, not an event: the dialog has to survive a rotation, and a one-shot
     * event is gone by the time the screen comes back — the user would be left
     * with a task that silently refused to close.
     */
    private val pendingBlockedClose = MutableStateFlow<BlockedCloseRequest?>(null)

    /**
     * Whether the repository has ANSWERED — separates "no answer yet" from "answered
     * and absent". The top-level combine reads this, not [taskFlow]: [taskFlow] starts
     * on a seeded null, so a combine fed directly by it emits `Error("Not found")` in
     * the instant before the repository's first emission, and every task-detail open
     * flashed the error screen.
     */
    private val taskLoad = MutableStateFlow<TaskLoad>(TaskLoad.Pending)

    private fun reportError(message: String) = tryEmit(TaskDetailUiEvent.Error(message))

    private fun reportSaved(message: String) = tryEmit(TaskDetailUiEvent.Saved(message))

    /**
     * Publishes a close that was refused until the user confirms it.
     *
     * The slot that refused the close raises this; the coordinator owns the state,
     * because two slots can refuse (the task on this screen and its subtasks) and
     * there must be exactly one place where the pending confirmation lives.
     */
    private fun raiseBlockedClose(request: BlockedCloseRequest) {
        pendingBlockedClose.value = request
    }

    private val draft =
        TaskDraftSlot(
            core = deps.core,
            context = deps.context,
            scope = vmScope,
            writer = writer,
            taskFlow = taskFlow,
            onError = ::reportError,
            // A debounced write is stored without a message of its own: the screen's
            // snackbar is for the operations the user asked for explicitly. The pill
            // is what says an inline edit landed, so the write reports itself here
            // and not through [reportSaved].
            onSaved = { tryEmit(TaskDetailUiEvent.SavedPulse) },
            // The write a pop asks for lands after this screen is gone, so its failure
            // is reported to the reporter and not only to the screen.
            crashReporter = crashReporter,
        )

    /**
     * Flushes any pending debounced title/description edits before navigation, and
     * hands back the write.
     *
     * The write goes to the writer's own scope, so it lands even though the disposal
     * that asked for it destroys this screen. The caller that wants to know whether
     * the edit landed awaits the returned write; the disposal, which cannot wait,
     * ignores it.
     */
    fun flushDraft(): Deferred<Result<Unit>> = draft.flush()

    private val entity =
        TaskEntitySlot(
            taskId = taskId,
            core = deps.core,
            children = deps.children,
            scope = vmScope,
            taskFlow = taskFlow,
            onError = ::reportError,
            onUndoRemoveTag = { tryEmit(TaskDetailUiEvent.UndoRemoveTag(it.id, it.name)) },
        )

    private val completion =
        TaskCompletionSlot(
            core = deps.core,
            context = deps.context,
            scope = vmScope,
            taskFlow = taskFlow,
            onError = ::reportError,
            onSaved = ::reportSaved,
            onBlockedClose = ::raiseBlockedClose,
        )

    private val children =
        TaskChildrenSlot(
            taskId = taskId,
            core = deps.core,
            children = deps.children,
            scheduling = deps.scheduling,
            context = deps.context,
            scope = vmScope,
            taskFlow = taskFlow,
            onError = ::reportError,
            onSaved = ::reportSaved,
            onBlockedClose = ::raiseBlockedClose,
            onUndoDeleteChecklistItem = { tryEmit(TaskDetailUiEvent.UndoDeleteChecklistItem(it)) },
            onUndoDeleteSubtask = { tryEmit(TaskDetailUiEvent.UndoDeleteSubtask(it.id, it.title)) },
        )

    private val reminders =
        TaskRemindersSlot(
            taskId = taskId,
            sourceViewId = sourceViewId,
            core = deps.core,
            scheduling = deps.scheduling,
            context = deps.context,
            scope = vmScope,
            onError = ::reportError,
        )

    private val lifecycle =
        TaskLifecycleSlot(
            core = deps.core,
            scheduling = deps.scheduling,
            scope = vmScope,
            taskFlow = taskFlow,
            onError = ::reportError,
            onUndoDelete = { tryEmit(TaskDetailUiEvent.UndoDelete(it.id)) },
            onUndoArchive = { tryEmit(TaskDetailUiEvent.UndoArchive(it.id)) },
            onUndoDeleteSeries = { ids ->
                tryEmit(TaskDetailUiEvent.UndoDeleteSeries(ids, dates = ids.size))
            },
            onNavigateBack = { tryEmit(TaskDetailUiEvent.NavigateBack) },
            onSaved = ::reportSaved,
        )

    private val ai =
        TaskAiSlot(
            ai = deps.ai,
            collaboration = deps.collaboration,
            context = deps.context,
            scope = vmScope,
            taskFlow = taskFlow,
            onError = ::reportError,
            onSaved = ::reportSaved,
        )

    private val backlinks =
        TaskBacklinksCollector(
            collaboration = deps.collaboration,
            scope = vmScope,
            taskFlow = taskFlow,
        )

    /**
     * The link preview under the title.
     *
     * Fed by the title **draft**, so the card follows the title as it is typed rather
     * than waiting for the debounced write. Absent when the graph supplies no
     * repository — a test with no business reading the network builds none, and the
     * screen then shows no card.
     */
    private val linkPreview =
        deps.linkPreview?.let { repository ->
            TaskLinkPreviewSlot(
                previews = repository,
                scope = vmScope,
                draftFlow = draft.state,
            )
        }

    private val logbook =
        TaskLogbookCollector(
            notesRepo = deps.collaboration.notesRepo,
            timeTrackingRepo = deps.collaboration.timeTrackingRepo,
            scope = vmScope,
            taskFlow = taskFlow,
        )

    private val timeSlot =
        TaskTimeSlot(
            taskId = taskId,
            timeTrackingRepo = deps.collaboration.timeTrackingRepo,
            currentUser = deps.collaboration.currentUser,
            scope = vmScope,
            taskFlow = taskFlow,
        )

    private val proposalsCollector =
        if (deps.collaboration.proposals != null) {
            TaskProposalsCollector(
                scope = vmScope,
                proposals = deps.collaboration.proposals.watchProposalsForTask(taskId),
            )
        } else {
            null
        }

    /**
     * The five operations every proposal surface performs.
     *
     * The review screen and the note editor answer a proposal the same way this
     * screen does, so the operations live in [ProposalDecisions] and this
     * coordinator brings its own wording and its own failure store.
     *
     * The collaboration dependencies are optional: a task detail without a
     * proposal write path has nothing to decide, and the operations say so
     * instead of throwing.
     */
    private val proposalDecisions =
        ProposalDecisions(
            applyProposalItem = deps.collaboration.applyProposal,
            editProposalItem = deps.collaboration.editProposal,
            style = ProposalDecisionStyles.taskDetail,
            errors =
                ProposalErrorSink { label, message, error ->
                    // The failure is shown and it is reported: a failure the user can see
                    // is not the one the crash reporter gets to hear about, and one it
                    // cannot see is a change the user did not decide about. The scope's
                    // handler used to report it, because the exception flew past the
                    // decisions; now that it is caught here, the report is here too.
                    crashReporter.report(error = error, issueKey = (error as? AppError)?.code ?: label)
                    tryEmit(TaskDetailUiEvent.Error(message))
                },
            userId = { deps.collaboration.currentUser.scopedUserId.value },
            withdrawProposal =
                deps.collaboration.proposals?.let { repository ->
                    { proposalId: ProposalId, userId: UserId -> repository.retract(proposalId, userId) }
                },
        )

    /**
     * Combines time tracking, first-run, and AI proposals into one partition.
     *
     * Deliberately NOT a `stateIn(WhileSubscribed)`: the running timer is one of the
     * inputs, and `WhileSubscribed(5_000)` keeps that upstream alive for five seconds
     * after the last subscriber goes away — which in a Compose UI test means the
     * recomposer never reaches idle and `captureToImage` blocks forever. A plain
     * `MutableStateFlow` fed by a `collect` is the canonical shape here.
     */
    private val extrasState: StateFlow<TaskDetailExtras> =
        MutableStateFlow<TaskDetailExtras>(TaskDetailExtras.Unresolved).also { sink ->
            scope.launch {
                combineStates(
                    timeSlot.state,
                    children.state,
                    taskFlow,
                    proposalsCollector?.state ?: flowOf(emptyList<AiProposal>()),
                    proposalDecisions.failures,
                    linkPreview?.state ?: flowOf(persistentListOf()),
                ) { timeState, childrenState, task, proposals, failures, preview ->
                    val firstRun = resolveFirstRun(childrenState, task)
                    TaskDetailExtras.Ready(
                        timeSlotState = timeState,
                        firstRun = firstRun,
                        // Built here, once per emission: the screen hands them to
                        // composables as they are, and the compiler compares them by
                        // their contents.
                        proposals = proposals.toImmutableList(),
                        proposalFailures = failures.toImmutableMap(),
                        linkPreviews = preview,
                    )
                }.collect { sink.value = it }
            }
        }

    init {
        // No addCloseable(scope): MviViewModel's initializer already registers it.
        scope.launch {
            combine(flowOf(taskId), retryVersion) { id, _ -> id }
                .flatMapLatest { deps.core.taskRepo.observe(it) }
                .catch { reportError(it.message ?: "Error") }
                .collect { task ->
                    loadable.value = task
                    taskLoad.value = if (task == null) TaskLoad.Missing else TaskLoad.Found(task)
                    if (task != null) draft.seed(task.title, task.descriptionRichHtml)
                }
        }
        scope.launch {
            combineStates(
                taskLoad,
                draft.state,
                entity.state,
                children.state,
                reminders.state,
                backlinks.state,
                logbook.state,
                extrasState,
                proposalsCollector?.state ?: flowOf(emptyList()),
                pendingBlockedClose,
            ) {
                load,
                draftState,
                entityState,
                childrenState,
                reminderState,
                backlinkState,
                logState,
                extras,
                _,
                blocked,
                ->
                when (load) {
                    is TaskLoad.Pending -> {
                        TaskDetailUiState.Loading
                    }

                    is TaskLoad.Missing -> {
                        TaskDetailUiState.Error("Not found")
                    }

                    is TaskLoad.Found -> {
                        loadedState(
                            task = load.task,
                            draftState = draftState,
                            entityState = entityState,
                            childrenState = childrenState,
                            reminderState = reminderState,
                            backlinkState = backlinkState,
                            logState = logState,
                            extras = extras,
                            pendingBlockedClose = blocked,
                        )
                    }
                }
            }.catch { reportError(it.message ?: "Error") }
                .collect { setState(it) }
        }
    }

    /**
     * Builds the [TaskDetailUiState.Loaded] state from the nine combined inputs.
     *
     * Extracted from the top-level `combineStates` transform so the `when` over
     * [TaskLoad] stays single-line — a nested multi-line constructor inside a
     * `when` branch trips ktlint's IndentationRule (an analysis exception, not a finding).
     */
    @Suppress("LongParameterList")
    private fun loadedState(
        task: Task,
        draftState: TaskDetailDraft,
        entityState: TaskEntityState,
        childrenState: TaskChildrenState,
        reminderState: TaskRemindersState,
        backlinkState: TaskBacklinksState,
        logState: TaskLogbookState,
        extras: TaskDetailExtras,
        pendingBlockedClose: BlockedCloseRequest?,
    ): TaskDetailUiState.Loaded =
        TaskDetailUiState.Loaded(
            ui =
                TaskDetailUi(
                    task = task,
                    titleDraft = draftState.title,
                    descriptionDraft = draftState.description,
                    project = entityState.project,
                    tags = entityState.tags.toImmutableList(),
                    checklist = childrenState.checklist.toImmutableList(),
                    reminders = reminderState.reminders.toImmutableList(),
                    subtasks = childrenState.subtasks.toImmutableList(),
                    blockedBy = task.blockedBy.toImmutableSet(),
                    followsUp = task.followsUp.toImmutableSet(),
                    relatedTasks = entityState.relatedTasks.toImmutableList(),
                    linkedNotes = backlinkState.notes.toImmutableList(),
                    linkedTasks = backlinkState.tasks.toImmutableList(),
                    logbookEntries = logState.allEntries.toImmutableList(),
                    timeSlotState =
                        when (val ex = extras) {
                            is TaskDetailExtras.Unresolved -> TaskTimeSlotState.Idle
                            is TaskDetailExtras.Ready -> ex.timeSlotState
                        },
                    seriesMembers = entityState.seriesMembers.toImmutableList(),
                    firstRun =
                        when (val ex = extras) {
                            is TaskDetailExtras.Unresolved -> FirstRun.Unresolved
                            is TaskDetailExtras.Ready -> ex.firstRun
                        },
                ),
            extras = extras,
            pendingBlockedClose = pendingBlockedClose,
        )

    private fun resolveFirstRun(
        childrenState: TaskChildrenState,
        task: Task?,
    ): FirstRun =
        when {
            task == null -> {
                FirstRun.Established
            }

            else -> {
                FirstRunResolver.resolve(
                    hasBody = !task.description.isNullOrBlank(),
                    checklistCount = childrenState.checklist.size,
                    completedSubtaskCount = childrenState.subtasks.count { it.isCompleted },
                    ageMs = (deps.context.clock.now() - task.createdAt).inWholeMilliseconds.coerceAtLeast(0L),
                )
            }
        }

    /** Re-subscribes to the task after a load failure. */
    fun retry() {
        taskLoad.value = TaskLoad.Pending
        retryVersion.value++
    }

    // LongMethod and CyclomaticComplexMethod are both suppressed, and both for the
    // same reason: this is a dispatch table for a sealed hierarchy, and splitting
    // it up would move the routing away from the list of routes. The complexity
    // grew by four when the timer intents stopped being passed through as-is and
    // started being translated (#212) — each one needs its own construction now.
    // That is a real cost, paid deliberately: passing the object straight through
    // is precisely what made every timer intent land in a silent `else`.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    override fun onIntent(intent: TaskDetailIntent.Domain) {
        when (intent) {
            is TaskDetailIntent.Domain.ToggleComplete -> {
                completion.onIntent(intent)
            }

            // The task being confirmed may be the task on this screen or one of its
            // subtasks, so both slots are told. Each one acts only if the id is its
            // own, so handing it to both is safe.
            is TaskDetailIntent.Domain.ConfirmBlockedClose -> {
                pendingBlockedClose.value = null
                completion.onIntent(intent)
                children.onIntent(intent)
            }

            is TaskDetailIntent.Domain.DismissBlockedClose -> {
                pendingBlockedClose.value = null
            }

            is TaskDetailIntent.Domain.TitleChanged,
            is TaskDetailIntent.Domain.DescriptionChanged,
            -> {
                draft.onIntent(intent)
            }

            is TaskDetailIntent.Domain.SetSchedule,
            is TaskDetailIntent.Domain.SetStartDate,
            is TaskDetailIntent.Domain.SetStartTime,
            is TaskDetailIntent.Domain.SetPriority,
            is TaskDetailIntent.Domain.SetWorkflowState,
            is TaskDetailIntent.Domain.SetProject,
            is TaskDetailIntent.Domain.SetTags,
            is TaskDetailIntent.Domain.RemoveTag,
            is TaskDetailIntent.Domain.RestoreTag,
            is TaskDetailIntent.Domain.SetKind,
            is TaskDetailIntent.Domain.TogglePinned,
            is TaskDetailIntent.Domain.SetRecurrence,
            is TaskDetailIntent.Domain.SetDependencies,
            is TaskDetailIntent.Domain.SetDependencyRelations,
            is TaskDetailIntent.Domain.SetEstimate,
            is TaskDetailIntent.Domain.ApplyToAllOccurrences,
            is TaskDetailIntent.Domain.DetachFromSeries,
            -> {
                entity.onIntent(intent)
            }

            is TaskDetailIntent.Domain.ToggleChecklistItem,
            is TaskDetailIntent.Domain.DeleteChecklistItem,
            is TaskDetailIntent.Domain.AddChecklistItem,
            is TaskDetailIntent.Domain.MoveChecklistItem,
            is TaskDetailIntent.Domain.MoveSubtask,
            is TaskDetailIntent.Domain.ToggleSubtask,
            is TaskDetailIntent.Domain.DeleteSubtask,
            is TaskDetailIntent.Domain.RestoreChecklistItem,
            is TaskDetailIntent.Domain.RestoreSubtask,
            is TaskDetailIntent.Domain.AddSubtask,
            -> {
                children.onIntent(intent)
            }

            is TaskDetailIntent.Domain.SetReminder,
            is TaskDetailIntent.Domain.DeleteReminder,
            -> {
                reminders.onIntent(intent)
            }

            is TaskDetailIntent.Domain.Delete,
            is TaskDetailIntent.Domain.Archive,
            is TaskDetailIntent.Domain.Restore,
            is TaskDetailIntent.Domain.Unarchive,
            is TaskDetailIntent.Domain.DeleteSeries,
            is TaskDetailIntent.Domain.RestoreSeries,
            -> {
                lifecycle.onIntent(intent)
            }

            is TaskDetailIntent.Domain.RunAiAction -> {
                ai.onIntent(intent)
            }

            is TaskDetailIntent.Domain.HideLinkPreview -> {
                linkPreview?.onIntent(intent)
            }

            is TaskDetailIntent.Domain.Share -> {
                vmScope.launch { shareCurrentTask() }
            }

            is TaskDetailIntent.Domain.Start -> {
                timeSlot.onIntent(TaskTimeSlotIntent.Start)
            }

            is TaskDetailIntent.Domain.Stop -> {
                timeSlot.onIntent(TaskTimeSlotIntent.Stop)
            }

            is TaskDetailIntent.Domain.CreateManual -> {
                timeSlot.onIntent(
                    TaskTimeSlotIntent.CreateManual(
                        startedAtMs = intent.startedAtMs,
                        endedAtMs = intent.endedAtMs,
                        kind = intent.kind,
                        note = intent.note,
                    ),
                )
            }

            is TaskDetailIntent.Domain.Tick -> {
                timeSlot.onIntent(TaskTimeSlotIntent.Tick(intent.elapsedMs))
            }

            is TaskDetailIntent.Domain.ConfirmProposalItem -> {
                vmScope.launch {
                    proposalDecisions.applyChange(intent.itemId)
                }
            }

            is TaskDetailIntent.Domain.RejectProposalItem -> {
                vmScope.launch {
                    proposalDecisions.turnDownChange(intent.itemId, intent.reason)
                }
            }

            is TaskDetailIntent.Domain.EditProposalItem -> {
                vmScope.launch {
                    proposalDecisions.changeValue(intent.itemId, intent.text)
                }
            }

            is TaskDetailIntent.Domain.ConfirmAllProposalItems -> {
                vmScope.launch {
                    proposalDecisions.applyAll(intent.proposalId)
                }
            }

            is TaskDetailIntent.Domain.DismissProposal -> {
                vmScope.launch {
                    proposalDecisions.withdraw(intent.proposalId)
                }
            }
        }
    }

    /**
     * Hands the task's own text to the platform's share.
     *
     * The text is read from the task the screen is showing, and not from a callback
     * the UI hands over: a share built from a projection would leave the description
     * behind — the very text the user wrote. The same builder the agenda uses is used
     * here, so one task is shared the same way everywhere.
     *
     * What came back is reported as it is. The app knows the platform took the text;
     * it does not know that any receiving app ever delivered it, so it does not say
     * so.
     */
    @Suppress("TooGenericExceptionCaught") // any failure of the platform is a share that did not happen
    private fun shareCurrentTask() {
        val task = taskFlow.value
        if (task == null) {
            reportError("The task is no longer there")
            return
        }
        val outcome =
            try {
                deps.sharePort.shareText(task.title, TaskShareText.of(task))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportError(failure.message ?: "Could not share the task")
                return
            }
        tryEmit(TaskDetailUiEvent.ShareFinished(outcome))
    }

    /**
     * Repository answer state for the observed task. Kept private: only the top-level
     * combine branches on it — slots keep consuming [Task] via `taskFlow`.
     */
    private sealed interface TaskLoad {
        /** The repository has not answered yet — the screen stays on its loading shell. */
        data object Pending : TaskLoad

        /** The repository answered: the task exists. */
        data class Found(val task: Task) : TaskLoad

        /** The repository answered: no such task for the current user. */
        data object Missing : TaskLoad
    }
}
