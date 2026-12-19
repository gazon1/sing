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
import com.singularity.todo.feature.reminders.TaskReminderCleanup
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
import kotlin.time.Clock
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
 *
 * The draft's write path lives in [ProjectDetailDraftPersistence]: it is the part
 * that outlives this ViewModel, and it is long enough to have needed a
 * `LargeClass` suppression here.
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
     * Removes a task's reminders together with the task itself.
     *
     * `taskRepo.softDelete` writes the task row and touches nothing in the reminder
     * store, so a delete that only wrote the task row left the reminder rows behind —
     * armed, deliverable, and attached to a task the user can no longer see in the
     * active lists. The rule about what may fail during that cleanup is stated once,
     * in the collaborator, because it is the same rule everywhere a task leaves the
     * active lists.
     */
    private val reminderCleanup: TaskReminderCleanup,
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
     * Serializes project writes across ViewModels and owns the outliving draft-write scope.
     *
     * Every write persists via [UpdateProjectUseCase] — a read-modify-write — so two
     * writes in flight would otherwise read the same row and let the second overwrite the
     * first's edit. The draft's write ([writeCurrentDraft]), the debounced inline edits and
     * any other intent-driven update all pass through here.
     *
     * The draft write and the intent-driven updates (colour, icon, parent, ...) share
     * this per-project queue. One reservation per write, taken at request time, so a
     * late-arriving flush cannot overtake a newer edit and the draft write cannot
     * interleave with a row rewrite. No in-VM mutex: holding a mutex while waiting for
     * the queue would deadlock with a queue-held write that needs the mutex.
     */
    private val writeCoordinator: ProjectWriteCoordinator,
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

    /**
     * The draft's persistence: the debounced edit, the awaited flush and the
     * disposal write.
     *
     * The write path is the part of this ViewModel that outlives it, and it is
     * long enough to have needed a `LargeClass` suppression here. It lives in its
     * own class now, and the boundaries stay where they were: the bridge owns the
     * field's push, the write coordinator owns the order of the writes, the draft
     * state owns the text.
     */
    private val draftPersistence =
        ProjectDetailDraftPersistence(
            projectId = projectId,
            projectRepo = projectRepo,
            draftState = draftState,
            writeCoordinator = writeCoordinator,
            clock = clock,
            crashReporter = crashReporter,
            scope = scope,
            onWritten = { _lastEditedAt.value = clock.now() },
            onFailure = { message -> emit(ProjectDetailUiEvent.ShowError(message)) },
        )

    /**
     * Writes the pending draft and suspends until the write has landed.
     *
     * The screen awaits this before it navigates back: the write outlives the
     * screen, but a navigation that does not wait for it leaves the user with an
     * edit that may or may not have been saved. Awaiting it makes the outcome
     * known — the caller gets the result and can stay on the screen when the write
     * failed.
     */
    suspend fun flushDraft(): Result<Unit> = draftPersistence.flushDraft()

    /**
     * Starts the draft write without waiting for it.
     *
     * The disposal cannot wait: it is not a suspending context, and the screen it
     * tears down is the thing that asked for the write. The write belongs to the
     * writer, so it lands whether or not the screen is still there.
     */
    fun flushDraftOnDispose() = draftPersistence.flushDraftOnDispose()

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
                    reminderCleanup
                        .withRemindersRemoved(intent.taskId, taskRepo.currentUserId()) {
                            taskRepo.softDelete(intent.taskId).getOrThrow()
                        }.onSuccess { vmScope.launch { emit(ProjectDetailUiEvent.UndoDeleteTask(intent.taskId)) } }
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
     * The use case serializes through [writeCoordinator], so the draft write and any
     * intent-driven update land one at a time instead of racing on the row.
     *
     * This is the path of the *intent-driven* updates — the colour, the icon, the parent.
     * The two editable fields have their own path, [writeCurrentDraft], because they are
     * written by the draft: the debounced edit and the explicit flush go through it, and
     * it is the one that has to survive the screen.
     */
    private fun mutate(transform: Project.() -> Project) {
        emitError("Update project failed", ProjectDetailUiEvent::ShowError) {
            // User-intent mutations are serialized but not stale-dropped: dropping an
            // explicit intent because another write won a race would lose user input.
            updateProject(projectId, transform = transform).also {
                if (it.isSuccess) _lastEditedAt.value = clock.now()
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
}
