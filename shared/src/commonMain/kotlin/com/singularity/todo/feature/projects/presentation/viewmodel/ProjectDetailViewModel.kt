package com.singularity.todo.feature.projects.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.llm.AI_NOT_CONFIGURED
import com.singularity.todo.core.notifications.NotificationsSettingsRepository
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.settings.SettingsDefaults
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.core.ui.debounce.Debouncer
import com.singularity.todo.feature.ai.use_cases.ProjectReviewUseCase
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.domain.state.ProjectDetailUiEvent
import com.singularity.todo.feature.projects.domain.usecase.CloseProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectCloseOutcome
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.model.ParentOption
import com.singularity.todo.feature.projects.presentation.model.ProjectDetailUi
import com.singularity.todo.feature.projects.presentation.model.TagGroupOption
import com.singularity.todo.feature.projects.presentation.state.ProjectBriefUiState
import com.singularity.todo.feature.projects.presentation.state.ProjectCloseConfirmation
import com.singularity.todo.feature.projects.presentation.state.ProjectDetailUiState
import com.singularity.todo.feature.reminders.domain.port.ProjectRemindersRepository
import com.singularity.todo.feature.tags.domain.port.TagGroupRepository
import com.singularity.todo.feature.tasks.domain.model.CreateTaskInput
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskKind
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * ViewModel for [com.singularity.todo.feature.projects.presentation.screen.ProjectDetailScreen].
 *
 * Subscribes to the project repository ONCE; the task/child/parent streams derive
 * tasks, and aggregate counts into a single [ProjectDetailUi].
 * Inline edits (name, description) use silent debounce — they update [_lastEditedAt]
 * but do NOT emit [ProjectDetailUiEvent.Saved].
 *
 * [_lastEditedAt] is a continuous state exposed as [lastEditedAt] for the screen
 * to render "Saved X ago" via [formatSavedRelative].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectDetailViewModel(
    private val projectId: ProjectId,
    private val projectRepo: ProjectsRepository,
    private val taskRepo: TaskRepository,
    private val tagGroupRepo: TagGroupRepository,
    private val deleteProject: DeleteProjectUseCase,
    private val closeProject: CloseProjectUseCase,
    private val updateProject: UpdateProjectUseCase,
    private val updateTask: UpdateTaskUseCase,
    private val createTaskUseCase: CreateTaskUseCase,
    private val projectReminders: ProjectRemindersRepository,
    /**
     * Read for exactly one value: `reminderDefault`, the user's default reminder
     * offset from Notification settings.
     *
     * It preselects the reminder picker when the project has no reminder yet — it
     * does not create one. Before this read the setting was persisted, exported,
     * rendered in Settings, and consumed by nothing: a control whose value changed
     * nothing anywhere, which is what `check-dead-settings` exists to name.
     */
    private val notificationsSettings: NotificationsSettingsRepository,
    private val recentEmojiStore: RecentEmojiStore,
    val clock: Clock,
    /**
     * The AI review of this project, when AI is configured.
     *
     * Optional for the same reason the project list's review is: AI is not
     * configured on every platform, and a project detail screen that cannot review
     * is still a project detail screen.
     */
    private val projectReview: ProjectReviewUseCase? = null,
    /**
     * The reporter the handled failures go to.
     *
     * Held, not just passed on: the flush write outlives the ViewModel, so its failure
     * is reported from a scope this ViewModel does not own — and by then the event bus
     * that would have told the user is closed. The report is what is left.
     */
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    /**
     * The writer that owns the write the disposal asks for.
     *
     * The draft is flushed by the disposal that destroys this screen, so the write it
     * starts cannot belong to the ViewModel's scope: the ViewModel is cleared by that
     * same disposal, and the write would be cancelled by the very ask that wanted it
     * (#3298). The writer's own scope owns it instead.
     *
     * Required, and not defaulted: a default would build a writer here that nothing
     * owns and nobody cancels, and the ownership of that scope would be invisible at
     * every other place that constructs the ViewModel.
     */
    private val draftWriter: ProjectDetailDraftWriter,
    /** Serializes project writes across ViewModels; null disables stale-write dropping. */
    private val writeCoordinator: ProjectWriteCoordinator? = null,
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<ProjectDetailUiState, ProjectDetailIntent.Domain, ProjectDetailUiEvent>(
        initialState = ProjectDetailUiState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * The emoji the user picked recently, for the icon picker.
     *
     * Read by the screen, written by this ViewModel when an icon is picked —
     * the picker itself only draws what it is given.
     */
    val recentEmojis: Flow<ImmutableList<String>> = recentEmojiStore.recent

    // ─── UI State ───────────────────────────────────────────────────────────────

    // The three flows below are inputs to the state `combine` in [init], not part of
    // the public surface. The screen reads them from [ProjectDetailUiState.Content], so
    // it observes one atomic snapshot instead of collecting four flows independently.
    // [lastEditedAt] is deliberately NOT folded in: it is written by [mutate] after the
    // repository write, not by the combine, so putting it in Content would give the
    // state two writers and open a lost-update window.

    private val hideCompletedFlow = MutableStateFlow(false)

    /**
     * A project close that was refused until the user confirms it.
     *
     * State, not an event: the confirmation has to survive a rotation, and a
     * one-shot event is gone by the time the screen comes back — the user would be
     * left with a project that silently refused to close.
     */
    private val pendingCloseConfirmation = MutableStateFlow<ProjectCloseConfirmation?>(null)

    /**
     * Hides tasks blocked by unfinished dependencies.
     *
     * Folded into [TaskVisibility] rather than combined as a sixth flow — see that
     * type's KDoc for the arity reason.
     */
    private val hideBlockedFlow = MutableStateFlow(false)

    /**
     * What the project brief is doing.
     *
     * The brief is generated on demand and shown in a sheet, so its state is its
     * own stream rather than a field of [ProjectDetailUiState]: the sheet is drawn
     * over the whole screen, and a brief that only existed as a field would have
     * to survive every re-layout of the content below it.
     */
    private val _briefState = MutableStateFlow<ProjectBriefUiState>(ProjectBriefUiState.Hidden)

    /** The brief, for the sheet that shows it. */
    val briefState: StateFlow<ProjectBriefUiState> = _briefState.asStateFlow()

    /**
     * The brief request that is running, if any.
     *
     * Held so that closing the sheet — or asking for a second brief — can cancel the
     * request in flight instead of letting its answer arrive into a closed sheet.
     */
    private var briefJob: Job? = null

    private val visibilityFlow = combine(hideCompletedFlow, hideBlockedFlow, ::TaskVisibility)

    /** Emits null on start (loading placeholder), then the project flow. */
    private val _projectFlow = MutableStateFlow<Project?>(null)

    /** Set when loading the project fails, so the screen can leave the loading branch. */
    private val _loadErrorFlow = MutableStateFlow<String?>(null)

    /**
     * Reactive list of parent-picker options, derived from [projectFlow] and
     * [ProjectsRepository.watchProjects]. Excludes the current project (cycle prevention)
     * and already-deleted / non-root projects.
     */
    private val parentOptionsFlow = MutableStateFlow<List<ParentOption>>(emptyList())

    /**
     * All active tasks that are NOT in this project — for the "add existing task"
     * quick-add picker. Excludes inbox tasks (projectId == null) and completed tasks.
     * Sorted by dueDate ascending (nulls last), then updatedAt descending.
     */
    private val availableTasksFlow = MutableStateFlow<List<Task>>(emptyList())

    /**
     * Reactive list of tag-group picker options, derived from [_projectFlow] and
     * [TagGroupRepository.observeAll]. Excludes soft-deleted groups.
     */
    private val tagGroupOptionsFlow = MutableStateFlow<List<TagGroupOption>>(emptyList())

    /**
     * When this project's reminder fires, and what the picker should preselect.
     *
     * Declared before the `init` below because a collector launched from that
     * `init` reads it — see [draftState] for why that ordering is load-bearing
     * rather than cosmetic.
     */
    private val reminderCoordinator =
        ProjectReminderCoordinator(
            projectId = projectId,
            project = { _projectFlow.value },
            reminders = projectReminders,
            defaultOffset = notificationsSettings.reminderDefault,
        )

    /**
     * The ViewModel's own slot for the pair, feeding the second `combine`.
     *
     * Seeded with [SettingsDefaults.Notifications.REMINDER_DEFAULT] rather than a
     * null default so the picker always has something to preselect before the
     * first emission arrives. Seeded from the constant rather than from the
     * repository's own default so this class does not silently become a second
     * source of truth for what "no setting" means.
     */
    private val reminderOffsetsFlow =
        MutableStateFlow(
            ReminderOffsets(
                current = null,
                default = SettingsDefaults.Notifications.REMINDER_DEFAULT,
            ),
        )

    /**
     * Draft state — single source of truth for editable name/description.
     *
     * Declared before the `init` blocks that use it. Kotlin runs property
     * initializers and `init` blocks in declaration order, so a property declared
     * *after* such an `init` is still null while a coroutine launched from that
     * `init` may already be running. Not a theoretical hazard: this ordering made
     * `ProjectsFlowTest.opening_a_project_reaches_its_detail_screen` fail with an
     * NPE roughly 1 run in 2, depending on whether the coroutine got dispatched
     * before construction finished.
     */
    val draftState = ProjectDetailDraftState()

    init {
        // Single project observer: feeds [projectFlow] and seeds the editable draft.
        // All other streams derive from [projectFlow] instead of re-subscribing to the
        // repository (one Room observer, not five).
        vmScope.launch {
            @Suppress("TooGenericExceptionCaught")
            try {
                projectRepo
                    .observe(projectId)
                    .onStart { emit(null) }
                    .collect { project ->
                        _projectFlow.value = project
                        if (project != null && !project.isDeleted) {
                            draftState.seed(
                                project.name,
                                project.description
                                    ?: "",
                            )
                        }
                    }
            } catch (e: Exception) {
                _loadErrorFlow.value = e.toMessage("Load failed")
            }
        }

        // The configured default offset — preselects the picker, creates nothing.
        // Both reminder values (the project's own offset and the user's default)
        // arrive as one [ReminderOffsets] emission, so the collector below is the
        // only thing in this file that knows reminders have two inputs.
        vmScope.launch {
            reminderCoordinator.offsets.collect { reminderOffsetsFlow.value = it }
        }

        // Parent-picker options
        vmScope.launch {
            combine(
                _projectFlow,
                projectRepo.observeAll(),
            ) { project, allProjects ->
                if (project == null) {
                    emptyList()
                } else {
                    allProjects
                        .filter { it.id != project.id && it.parentId == null && !it.isDeleted }
                        .map { ParentOption(it.id, it.name, it.id == project.parentId) }
                }
            }.collect { parentOptionsFlow.value = it }
        }

        // Quick-add picker candidates
        vmScope.launch {
            taskRepo
                .observeByFilter(TaskFilter.All)
                .map { all -> ProjectTaskListDeriver.quickAddCandidates(all, projectId) }
                .collect { availableTasksFlow.value = it }
        }

        // Tag-group picker options
        vmScope.launch {
            combine(
                _projectFlow,
                tagGroupRepo.observeAll(),
            ) { project, allGroups ->
                if (project == null) {
                    emptyList()
                } else {
                    allGroups
                        .filter { it.deletedAt == null }
                        .map { group ->
                            TagGroupOption(
                                id = group.id,
                                name = group.name,
                                color = group.color,
                                isCurrent = group.id in project.inheritedTagGroupIds,
                            )
                        }
                }
            }.collect { tagGroupOptionsFlow.value = it }
        }

        // Collect state. Two nested combines rather than one 7-argument combine:
        // kotlinx only ships typed `combine` overloads up to 5 flows, and a 7-flow
        // vararg call would collapse to `Array<Any?>`.
        //
        // The tasks and children streams depend only on *whether* a project is loaded,
        // not on any field of it. Triggering them off a nullability signal rather than
        // the object itself means a field write does not cancel and recreate the
        // subscription — `flatMapLatest` restarts its upstream on every trigger emission.
        vmScope.launch {
            val hasProject = _projectFlow.map { it != null }.distinctUntilChanged()
            val projectStateRaw =
                combine(
                    _projectFlow,
                    hasProject.flatMapLatest { loaded ->
                        if (!loaded) flowOf(emptyList()) else taskRepo.observeByFilter(TaskFilter.ByProject(projectId))
                    },
                    hasProject.flatMapLatest { loaded ->
                        if (!loaded) flowOf(emptyList()) else projectRepo.observeChildrenOf(projectId)
                    },
                    // The parent stream does depend on a field, so it stays on the object.
                    _projectFlow.flatMapLatest { p ->
                        val parentId = p?.parentId
                        if (p == null || parentId == null) flowOf(null) else projectRepo.observe(parentId)
                    },
                    visibilityFlow,
                ) { project, tasks, childProjects, parent, visibility ->
                    when {
                        project == null -> {
                            ProjectDetailUiState.Loading
                        }

                        project.isDeleted -> {
                            ProjectDetailUiState.NotFound
                        }

                        else -> {
                            // `blockedIds` is resolved against the unfiltered list and only
                            // when the filter is on — see ProjectTaskListDeriver.
                            val blocked =
                                if (visibility.hideBlocked) {
                                    ProjectTaskListDeriver.blockedIds(tasks)
                                } else {
                                    emptySet()
                                }
                            ProjectDetailUiState.Content(
                                ui =
                                    ProjectDetailUi(
                                        project = project,
                                        tasks = ProjectTaskListDeriver.preview(tasks, visibility, blocked),
                                        // Counts come from the *unfiltered* list: "5 of 23"
                                        // must not become "5 of 5" when rows are hidden.
                                        totalCount = ProjectTaskListDeriver.totalCount(tasks),
                                        completedCount = ProjectTaskListDeriver.completedCount(tasks),
                                        childProjects = childProjects.toImmutableList(),
                                        parent = parent,
                                        inheritedTagGroupIds = project.inheritedTagGroupIds.toImmutableSet(),
                                    ),
                                hideCompleted = visibility.hideCompleted,
                                hideBlocked = visibility.hideBlocked,
                                parentOptions = persistentListOf(),
                                availableTasks = persistentListOf(),
                                tagGroups = persistentListOf(),
                            )
                        }
                    }
                }
            val projectState =
                projectStateRaw.combine(_loadErrorFlow) { state, err ->
                    if (err != null && state is ProjectDetailUiState.Loading) {
                        ProjectDetailUiState.Error(err)
                    } else {
                        state
                    }
                }
            combine(
                combine(
                    projectState,
                    parentOptionsFlow,
                    availableTasksFlow,
                    reminderOffsetsFlow,
                    tagGroupOptionsFlow,
                ) { state, parentOptions, availableTasks, offsets, tagGroups ->
                    if (state is ProjectDetailUiState.Content) {
                        state.copy(
                            parentOptions = parentOptions.toImmutableList(),
                            availableTasks = availableTasks.toImmutableList(),
                            tagGroups = tagGroups.toImmutableList(),
                            ui =
                                state.ui.copy(
                                    reminderOffsetMinutes = offsets.current,
                                    defaultReminderOffset = offsets.default,
                                ),
                        )
                    } else {
                        state
                    }
                },
                pendingCloseConfirmation,
            ) { state, pending ->
                if (state is ProjectDetailUiState.Content) {
                    state.copy(pendingCloseConfirmation = pending)
                } else {
                    state
                }
            }.collect { setState(it) }
        }
    }

    // ─── Silent debounce for inline edits ───────────────────────────────────────

    private val _lastEditedAt = MutableStateFlow<Instant?>(null)
    val lastEditedAt: StateFlow<Instant?> = _lastEditedAt

    /** Debouncer for silent inline edits (name, description). */
    private val debouncer = Debouncer(scope, 300.milliseconds)

    /**
     * Serialises project mutations.
     *
     * Every write persists via [UpdateProjectUseCase] — a read-modify-write — so two
     * writes in flight would otherwise read the same row and let the second overwrite the
     * first's edit. The draft's write ([writeCurrentDraft]), the debounced inline edits and
     * any other intent-driven update all pass through here.
     */
    private val mutationMutex = Mutex()

    /** The pending debounced write for the draft, cancelled by a flush. */
    private var draftDebounceJob: Job? = null

    /**
     * The draft write that was started last, if any.
     *
     * It is how a flush knows that the draft is already on its way to the repository:
     * one flush is one write, and a write that is already running carries the draft as
     * of the moment it took the lock — so the flush waits for it instead of writing the
     * same draft a second time.
     */
    private var draftWrite: Deferred<DraftWrite>? = null

    /**
     * Generation token for the last draft write intent started by this ViewModel.
     * A newer generation invalidates older in-flight/stale writes for the same project
     * when a [ProjectWriteCoordinator] is configured.
     */
    private var draftWriteGeneration: Long = 0L

    /** At most one dispose follow-up waiting for an in-flight write. */
    private var disposeFollowUpScheduled: Boolean = false

    init {
        startDebounceJobs()
    }

    /**
     * (Re)starts the silent debounce collector for the draft.
     *
     * The collector lives as long as the ViewModel, not as long as a screen composition:
     * an explicit flush cancels the pending work and writes the draft straight through, and
     * this restarts the collector so later edits debounce again instead of being lost.
     *
     * One collector for both fields: the name and the description are one row, and the
     * write that carries them is the same write the flush makes.
     */
    private fun startDebounceJobs() {
        draftDebounceJob?.cancel()
        draftDebounceJob =
            debouncer.debounce(draftState.state.map { draftValues(it) }) {
                onDraftEdited()
            }
    }

    /**
     * Writes the draft after a silent edit.
     *
     * The write is the same one the flush makes — the draft is written by one mechanism,
     * so the debounced edit and the explicit save have the same guarantee — and the
     * failure is told to the user, because the screen is still there to be told.
     *
     * A draft that was already tried is not tried again. The flush takes the pending
     * debounced work over and restarts the collector afterwards, so without this the
     * collector would fire on the draft the flush had just written and write it a
     * second time. One flush is one write — and the flush is one write even when the
     * debounce that follows it wakes up.
     *
     * A write that was *refused* is not tried again either: the user was told, and a
     * retry behind their back would only tell them twice. The retry is theirs to
     * trigger — another edit, or the save button.
     */
    private fun onDraftEdited() {
        val values = draftValues(draftState.current)
        val last = draftWrite
        if (last != null && last.isCompleted && !last.isCancelled) {
            val written = last.getCompleted()
            if (written.values == values) return
        }
        // The write belongs to the writer, not to this ViewModel: the disposal that asks
        // for the flush is the same disposal that clears the ViewModel, and a write on the
        // ViewModel's scope would be cancelled by its own ask.
        draftWriteGeneration = writeCoordinator?.nextGeneration() ?: (draftWriteGeneration + 1)
        val write = draftWriter.start { writeCurrentDraft() }
        draftWrite = write
        vmScope.launch {
            val written = write.await()
            if (written.result.isFailure) {
                emit(ProjectDetailUiEvent.ShowError(written.failureMessage()))
            }
        }
    }

    /**
     * Writes the draft as it is right now.
     *
     * The values are read *inside* the lock, not before it: a write that carried a
     * snapshot taken before the lock could land after a newer write and undo it. The
     * writer's scope runs on a background dispatcher, so the order in which two writes
     * reach the lock is not the order in which they were started.
     *
     * A draft that is not dirty is not written: the repository already holds what the
     * draft holds, and a write would only bump the row's timestamp.
     */
    private suspend fun writeCurrentDraft(): DraftWrite =
        mutationMutex.withLock {
            val draft = draftState.current
            val values = draftValues(draft)
            if (!draft.isDirty) {
                return@withLock DraftWrite(values, Result.success(Unit))
            }
            val generation = draftWriteGeneration
            val result =
                updateProject(projectId, generation = generation) { project ->
                    project.copy(
                        name = values.name,
                        description = values.description ?: project.description,
                    )
                }
            if (result.isSuccess) _lastEditedAt.value = clock.now()
            result.onFailure { failure -> reportDraftWriteFailure(failure) }
            DraftWrite(values, result)
        }

    /**
     * The values a write of the draft carries.
     *
     * The description is `null` when the draft says it was not edited: a project that has
     * no description holds an empty string in the draft, and writing that would turn
     * "no description" into "an empty description".
     *
     * @param draft the draft as it is now.
     */
    private fun draftValues(draft: ProjectDetailDraft): DraftValues =
        DraftValues(
            name = draft.name.value,
            description =
                if (draft.description.value != draft.originalDescription) {
                    draft.description.value
                } else {
                    null
                },
        )

    /**
     * Writes the pending draft and suspends until the write has landed.
     *
     * The screen awaits this before it navigates back: the write outlives the screen, but
     * a navigation that does not wait for it leaves the user with an edit that may or may
     * not have been saved. Awaiting it makes the outcome known — the caller gets the
     * result and can stay on the screen when the write failed.
     *
     * The write that is already running is waited for rather than repeated: one flush is
     * one write. A write that carried the draft as of an earlier moment is written again
     * — the loop — so an edit that landed while the write was running is not lost.
     *
     * @return the outcome of the write: success when the draft is persisted, failure when
     *   the repository refused it.
     */
    suspend fun flushDraft(): Result<Unit> {
        // The flush takes the pending debounced write over: the draft is written here,
        // and a debounce that fires afterwards would write the same draft again.
        draftDebounceJob?.cancel()
        draftDebounceJob = null
        try {
            var outcome: Result<Unit>? = null
            while (outcome == null) {
                outcome = flushStep()
            }
            return outcome
        } finally {
            // Later edits debounce again rather than being lost when the flush took the
            // pending work over.
            startDebounceJobs()
        }
    }

    /**
     * One turn of the flush.
     *
     * @return the outcome of the flush, or `null` when the draft has to be written again —
     *   an edit landed while the write was running, so the write does not carry it.
     */
    private suspend fun flushStep(): Result<Unit>? {
        val draft = draftState.current
        val values = draftValues(draft)
        val running = draftWrite
        return when {
            !draft.isDirty -> {
                Result.success(Unit)
            }

            running != null && !running.isCompleted -> {
                // A write is running. It carries the draft as of the moment it took the
                // lock, so it is waited for rather than repeated.
                val written = running.await()
                when {
                    written.result.isFailure -> written.result

                    draftValues(draftState.current) == written.values -> written.result

                    // An edit landed while the write was running: it is not in the write,
                    // so the draft is written again.
                    else -> writeNewDraft()
                }
            }

            running != null && running.isCompleted && !running.isCancelled -> {
                // A write already landed. It carries the draft only if it carried
                // *these* values — an edit since then is not in it. A write that was
                // refused is not a landing: the user asked to save, so the save is
                // tried again.
                val landed = running.getCompleted()
                if (landed.result.isSuccess && landed.values == values) {
                    landed.result
                } else {
                    writeNewDraft()
                }
            }

            else -> {
                writeNewDraft()
            }
        }
    }

    /**
     * Writes the draft once and waits for the write to land.
     *
     * The failure of *this* write is reported here: the user is still on the screen, and
     * the failure is the reason they stay there. A write that the debounce started has
     * already reported its own failure.
     *
     * @return the outcome of the write, or `null` when it landed but did not carry the
     *   draft as it is now, so the draft has to be written again.
     */
    private suspend fun writeNewDraft(): Result<Unit>? {
        draftWriteGeneration = writeCoordinator?.nextGeneration() ?: (draftWriteGeneration + 1)
        val write = draftWriter.start { writeCurrentDraft() }
        draftWrite = write
        val written = write.await()
        if (written.result.isFailure) {
            emit(ProjectDetailUiEvent.ShowError(written.failureMessage()))
            return written.result
        }
        return if (draftValues(draftState.current) == written.values) written.result else null
    }

    /**
     * Starts the draft write without waiting for it.
     *
     * The disposal cannot wait: it is not a suspending context, and the screen it tears
     * down is the thing that asked for the write. The write belongs to the writer, so it
     * lands whether or not the screen is still there.
     *
     * A draft that the awaited flush already wrote is not written again: the flush and
     * the disposal are one ask, not two. A draft whose write was *refused* is written
     * again: the disposal is the last chance the edit has.
     */
    fun flushDraftOnDispose() {
        val draft = draftState.current
        if (!draft.isDirty) return
        val values = draftValues(draft)
        val last = draftWrite
        if (last != null && last.isCompleted && !last.isCancelled) {
            val written = last.getCompleted()
            if (written.result.isSuccess && written.values == values) return
        }
        if (last != null && !last.isCompleted) {
            // A write is already in flight. Keep at most one follow-up that waits for
            // it and writes only if a newer revision is still dirty afterwards.
            if (disposeFollowUpScheduled) return
            disposeFollowUpScheduled = true
            val writerScope = this
            draftWriter.write {
                try {
                    last.await()
                    var latest = writerScope.draftWrite
                    if (latest != null && latest !== last && !latest.isCompleted) {
                        latest.await()
                        latest = writerScope.draftWrite
                    }
                    val current = writerScope.draftState.current
                    if (!current.isDirty) return@write
                    val currentValues = writerScope.draftValues(current)
                    if (
                        latest != null &&
                        latest.isCompleted &&
                        !latest.isCancelled &&
                        latest.getCompleted().let { it.result.isSuccess && it.values == currentValues }
                    ) {
                        return@write
                    }
                    writerScope.draftWriteGeneration =
                        writerScope.writeCoordinator?.nextGeneration()
                            ?: (writerScope.draftWriteGeneration + 1)
                    val followUp = writerScope.draftWriter.start { writerScope.writeCurrentDraft() }
                    writerScope.draftWrite = followUp
                    followUp.await()
                } finally {
                    writerScope.disposeFollowUpScheduled = false
                }
            }
            return
        }
        draftDebounceJob?.cancel()
        draftDebounceJob = null
        draftWriteGeneration = writeCoordinator?.nextGeneration() ?: (draftWriteGeneration + 1)
        val write = draftWriter.start { writeCurrentDraft() }
        draftWrite = write
    }

    /**
     * Reports a draft write that failed.
     *
     * The write outlives the screen that asked for it, so by the time it fails the user
     * may be gone and there is nobody left to tell. The report is the only trace that the
     * edit was lost, and an edit that is lost silently is the defect this whole path
     * exists to prevent.
     */
    private fun reportDraftWriteFailure(failure: Throwable) {
        crashReporter.report(failure, DRAFT_WRITE_FAILURE_ISSUE_KEY)
    }

    /**
     * The message a failed draft write is shown with.
     */
    private fun DraftWrite.failureMessage(): String =
        result.exceptionOrNull()?.toMessage("Update project failed") ?: "Update project failed"

    // ─── Intent dispatcher ─────────────────────────────────────────────────────

    /**
     * Единственный публичный метод для всех доменных операций.
     *
     * Routing-интенты ([ProjectDetailIntent.Routing]) обрабатываются экраном
     * и сюда не попадают.
     *
     * CyclomaticComplexMethod is suppressed for the same reason as in
     * [com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator]:
     * this is a dispatch table for a sealed hierarchy, and splitting it up would
     * move the routing away from the list of routes. The three close intents
     * grew it past the limit, and they are routes like any other.
     */
    @Suppress("CyclomaticComplexMethod")
    override fun onIntent(intent: ProjectDetailIntent.Domain) {
        when (intent) {
            // ── Visibility ──────────────────────────────────────────────────
            is ProjectDetailIntent.Domain.ToggleHideCompleted -> {
                hideCompletedFlow.value = !hideCompletedFlow.value
            }

            is ProjectDetailIntent.Domain.ToggleHideBlocked -> {
                hideBlockedFlow.value = !hideBlockedFlow.value
            }

            is ProjectDetailIntent.Domain.SetReminder -> {
                setReminder(intent.offsetMinutes)
            }

            // ── Inline edits — debounced, written to draft StateFlows ────────
            is ProjectDetailIntent.Domain.UpdateName -> {
                draftState.setName(intent.name)
            }

            is ProjectDetailIntent.Domain.UpdateDescription -> {
                draftState.setDescription(
                    intent.description
                        ?: "",
                )
            }

            // ── Pickers ─────────────────────────────────────────────────────
            is ProjectDetailIntent.Domain.UpdateColor -> {
                mutate { copy(color = intent.color) }
            }

            is ProjectDetailIntent.Domain.UpdateIcon -> {
                mutate { copy(icon = intent.icon) }
                // The history is a convenience around the pick, so it is written
                // after the pick was applied and never in front of it.
                recentEmojiStore.recordPickedIcon(intent.icon)
            }

            is ProjectDetailIntent.Domain.UpdateParent -> {
                mutate { copy(parentId = intent.parentId) }
            }

            is ProjectDetailIntent.Domain.UpdateInheritedTagGroups -> {
                // `setInheritedForProject` writes the join table AND the project document
                // (including updatedAt) AND enqueues the project for sync. The subsequent
                // `mutate` is the optimistic UI update — the actual persistence is done here.
                vmScope.launch {
                    tagGroupRepo.setInheritedForProject(projectId, intent.groupIds)
                }
                mutate { copy(inheritedTagGroupIds = intent.groupIds) }
            }

            is ProjectDetailIntent.Domain.UpdateDueDate -> {
                mutate { copy(dueDate = intent.dueDate) }
            }

            // ── Lifecycle ──────────────────────────────────────────────────
            is ProjectDetailIntent.Domain.ToggleArchive -> {
                mutate { copy(isDeleted = !isDeleted) }
            }

            is ProjectDetailIntent.Domain.Delete -> {
                vmScope.launch {
                    deleteProject(projectId)
                        .onSuccess { emit(ProjectDetailUiEvent.NavigateBack) }
                        .onFailure { emit(ProjectDetailUiEvent.ShowError(it.toMessage("Delete failed"))) }
                }
            }

            // ── Close ──────────────────────────────────────────────────────
            is ProjectDetailIntent.Domain.CloseProject -> {
                vmScope.launch {
                    runClose(force = false)
                }
            }

            is ProjectDetailIntent.Domain.ConfirmCloseProject -> {
                vmScope.launch {
                    runClose(force = true)
                }
            }

            is ProjectDetailIntent.Domain.DismissCloseProject -> {
                pendingCloseConfirmation.value = null
            }

            // ── Tasks ──────────────────────────────────────────────────────
            is ProjectDetailIntent.Domain.CreateTask -> {
                val trimmed = intent.title.trim()
                if (trimmed.isEmpty()) return
                emitError("Create task failed", ProjectDetailUiEvent::ShowError) {
                    createTaskUseCase(
                        CreateTaskInput(
                            title = trimmed,
                            projectId = projectId,
                            kind = TaskKind.Task,
                        ),
                    )
                }
            }

            is ProjectDetailIntent.Domain.MoveTaskToProject -> {
                emitError("Move task failed", ProjectDetailUiEvent::ShowError) {
                    updateTask.invoke(intent.taskId) { it.copy(projectId = projectId) }
                }
            }

            is ProjectDetailIntent.Domain.ToggleTaskPin -> {
                emitError("Pin failed", ProjectDetailUiEvent::ShowError) {
                    taskRepo.togglePinned(intent.taskId)
                }
            }

            is ProjectDetailIntent.Domain.DeleteTask -> {
                vmScope.launch {
                    taskRepo
                        .softDelete(intent.taskId)
                        .onSuccess { vmScope.launch { emit(ProjectDetailUiEvent.UndoDeleteTask(intent.taskId)) } }
                        .onFailure { tryEmit(ProjectDetailUiEvent.ShowError(it.toMessage("Delete task failed"))) }
                }
            }

            is ProjectDetailIntent.Domain.RestoreTask -> {
                vmScope.launch {
                    taskRepo.restore(intent.taskId)
                }
            }

            // ── Project brief ─────────────────────────────────────────────
            is ProjectDetailIntent.Domain.GenerateBrief -> {
                generateBrief()
            }

            is ProjectDetailIntent.Domain.DismissBrief -> {
                dismissBrief()
            }
        }
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    /**
     * Generates the brief for this project.
     *
     * The brief is grounded in the project's own rows — the tasks, their health, the
     * notes attached to them — so the use case is given the project's id and nothing
     * else: the model never gets to name the project it is talking about.
     *
     * The running request is held in [briefJob], so a dismissed sheet or a second
     * request cancels the one in flight: a result that arrives after the user closed
     * the sheet must not reopen it.
     */
    private fun generateBrief() {
        val review = projectReview
        if (review == null) {
            _briefState.value = ProjectBriefUiState.Failed(AI_NOT_CONFIGURED)
            return
        }
        briefJob?.cancel()
        _briefState.value = ProjectBriefUiState.Loading
        briefJob =
            vmScope.launch {
                val result = review(projectId)
                // The sheet was closed, or another request took over, while the model
                // was writing: this result owns nothing any more.
                ensureActive()
                _briefState.value =
                    result.fold(
                        onSuccess = { ProjectBriefUiState.Ready(it) },
                        onFailure = { ProjectBriefUiState.Failed(it.toMessage("Brief failed")) },
                    )
            }
    }

    /**
     * Closes the brief sheet and cancels the request behind it.
     *
     * Cancelling matters as much as hiding: a request that is still writing would
     * otherwise put its answer into the state and open the sheet again.
     */
    private fun dismissBrief() {
        briefJob?.cancel()
        briefJob = null
        _briefState.value = ProjectBriefUiState.Hidden
    }

    /**
     * Closes the project and the tasks that are still open in it.
     *
     * When one of those tasks has an unfinished prerequisite, the use case writes
     * nothing and answers [ProjectCloseOutcome.NeedsConfirmation]; the confirmation
     * is published in the state, and the user's answer comes back as
     * [ProjectDetailIntent.Domain.ConfirmCloseProject] — which retries with the
     * check forced.
     */
    private suspend fun runClose(force: Boolean) {
        if (force) pendingCloseConfirmation.value = null
        closeProject
            .close(projectId, force)
            .onSuccess { outcome ->
                when (outcome) {
                    is ProjectCloseOutcome.Closed -> {
                        emit(ProjectDetailUiEvent.NavigateBack)
                    }

                    is ProjectCloseOutcome.NeedsConfirmation -> {
                        pendingCloseConfirmation.value =
                            ProjectCloseConfirmation(
                                blockedTaskTitles = outcome.blockedTasks.map { it.title }.toImmutableList(),
                                openTaskCount = outcome.openTaskCount,
                            )
                    }
                }
            }.onFailure { emit(ProjectDetailUiEvent.ShowError(it.toMessage("Close failed"))) }
    }

    /**
     * Applies a mutation to the current project and persists via [updateProject].
     *
     * [UpdateProjectUseCase] re-reads the entity inside its own call, so the transform
     * always runs against the current row — there is no cached snapshot to go stale here.
     *
     * This is the path of the *intent-driven* updates — the colour, the icon, the parent.
     * The two editable fields have their own path, [writeCurrentDraft], because they are
     * written by the draft: the debounced edit and the explicit flush go through it, and
     * it is the one that has to survive the screen.
     */
    private fun mutate(transform: Project.() -> Project) {
        emitError("Update project failed", ProjectDetailUiEvent::ShowError) {
            // Serialised read-modify-write: the draft's write and any intent-driven
            // update land one at a time instead of racing on the row. The draft's write
            // takes the same lock, on the writer's own scope.
            mutationMutex.withLock {
                // User-intent mutations are serialized but not stale-dropped: dropping an
                // explicit intent because another write won a race would lose user input.
                updateProject(projectId, generation = null, transform = transform).also {
                    if (it.isSuccess) _lastEditedAt.value = clock.now()
                }
            }
        }
    }

    /**
     * Delegates the reminder write to [ProjectReminderCoordinator] and maps the
     * outcome onto a one-shot event.
     *
     * The coordinator returns a value rather than emitting, because it holds no
     * event bus — the ViewModel stays the only thing that can put something in
     * front of the user. The three cases below are the same three the old inline
     * helper produced; none of them is a new branch.
     */
    private fun setReminder(offsetMinutes: Int?) {
        vmScope.launch {
            when (val outcome = reminderCoordinator.set(offsetMinutes)) {
                is SetReminderOutcome.NoDueDate -> {
                    emit(ProjectDetailUiEvent.ShowError("Set a due date before adding a reminder."))
                }

                is SetReminderOutcome.Failed -> {
                    emit(ProjectDetailUiEvent.ShowError("Reminder: ${outcome.cause.message}"))
                }

                is SetReminderOutcome.Applied, is SetReminderOutcome.Removed -> {
                    Unit
                }
            }
        }
    }

    private companion object {
        /**
         * The issue key a failed draft write is grouped under.
         *
         * Machine-shaped, like every key that goes off-device: a fixed literal, never
         * derived from the failure's message or type. The write it names is the one the
         * draft makes — the last edit of a project that was left behind.
         */
        const val DRAFT_WRITE_FAILURE_ISSUE_KEY: String = "project.draft_write_failed"
    }
}

/**
 * One write of the draft: the values it carried and how it ended.
 *
 * The values are the point of the record. A write that carried older values than the
 * draft holds now did not save the draft, and the caller has to know that: it is the
 * difference between "the edit is saved" and "the edit was saved, but not the one the
 * user made last".
 *
 * @property values the values the write carried.
 * @property result the outcome of the write.
 */
private class DraftWrite(val values: DraftValues, val result: Result<Unit>)

/**
 * The values one write of the draft carries.
 *
 * @property name the name to write.
 * @property description the description to write, or `null` when the draft says the
 *   description was not edited and the row's own description has to stay.
 */
private data class DraftValues(val name: String, val description: String?)
