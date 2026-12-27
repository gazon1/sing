@file:Suppress("ImportOrdering", "LongMethod")

package com.singularity.todo.core.di

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.createBackgroundScope
import com.singularity.todo.core.observability.crashReportingFailureHandler
import com.singularity.todo.core.seed.SeedTaskWriter
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.core.tasks.FixedProfileTasksSettingsRepository
import com.singularity.todo.core.tasks.TasksSettingsRepository
import com.singularity.todo.feature.archive.ArchiveViewModel
import com.singularity.todo.feature.archive.data.TaskDaoArchiveRepositoryImpl
import com.singularity.todo.feature.archive.domain.port.ArchiveRepository
import com.singularity.todo.feature.checklist.data.ChecklistRepositoryImpl
import com.singularity.todo.feature.checklist.domain.port.ChecklistRepository
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileId
import com.singularity.todo.feature.search.SearchUseCase
import com.singularity.todo.feature.search.SearchViewModel
import com.singularity.todo.feature.search.data.SavedSearchRepositoryImpl
import com.singularity.todo.feature.search.domain.port.SavedSearchRepository
import com.singularity.todo.feature.search.query.DaoProjectLookup
import com.singularity.todo.feature.search.query.DaoTagLookup
import com.singularity.todo.feature.search.query.DefaultSearchQueryResolver
import com.singularity.todo.feature.search.query.ProjectLookup
import com.singularity.todo.feature.search.query.SearchQueryResolver
import com.singularity.todo.feature.search.query.TagLookup
import com.singularity.todo.feature.statistics.StatisticsDeps
import com.singularity.todo.feature.statistics.StatisticsViewModel
import com.singularity.todo.feature.tasks.data.AttachmentSaverImpl
import com.singularity.todo.feature.tasks.data.SeedTaskDaoWriter
import com.singularity.todo.feature.tasks.data.TaskRepositoryImpl
import com.singularity.todo.feature.tasks.domain.logic.DependencyValidatorImpl
import com.singularity.todo.feature.tasks.domain.logic.RecurrenceCalculator
import com.singularity.todo.feature.tasks.domain.model.AttachmentSaver
import com.singularity.todo.feature.tasks.domain.model.TaskAiDeps
import com.singularity.todo.feature.tasks.domain.model.TaskChildrenDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCollaborationDeps
import com.singularity.todo.feature.tasks.domain.model.TaskContextDeps
import com.singularity.todo.feature.tasks.domain.model.TaskCoreDeps
import com.singularity.todo.feature.tasks.domain.model.TaskDetailDeps
import com.singularity.todo.feature.tasks.domain.model.TaskSchedulingDeps
import com.singularity.todo.feature.tasks.domain.port.DependencyValidator
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.CompleteRecurringTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.CreateRecurringTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskFromDraft
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskFromDraftUseCase
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.DetachTaskFromSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.MergeTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.RepairRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.StartRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskMutationsUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskReopenUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.feature.tasks.presentation.nav.TaskDeepLink
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateDeps
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskDetailCoordinator
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/**
 * The task settings the tools read.
 *
 * ## Why the tools do not ask for the whole settings repository
 *
 * The application's settings live in the same store as the active profile id. A
 * process that was told which profile to serve — the tool server an external agent
 * talks to — must not open that store: the application is holding it, and the point of
 * the fixed profile is that this process does not go near the application's stored
 * profile state.
 *
 * The tools need exactly one setting, and they ask for it through the narrow
 * [TasksSettingsRepository] port. That port is what makes the isolation possible: a
 * tool that asked for the whole settings repository would pull the store in with it,
 * and the whole graph would open the file the application is holding.
 *
 * So the answer depends on the mode:
 * - **the application** gets the real setting, read from the real store;
 * - **a process told which profile to serve** gets the default, and opens nothing.
 *
 * @param fixedProfileId the profile this process works as, or null to use the stored one.
 */
fun tasksSettingsModule(fixedProfileId: ProfileId?): org.koin.core.module.Module =
    module {
        single<TasksSettingsRepository> {
            if (fixedProfileId != null) {
                FixedProfileTasksSettingsRepository()
            } else {
                get<SettingsRepository>()
            }
        }
    }

/**
 * Tasks feature DI: repositories, use cases, ViewModels.
 * Does NOT include AI tools — those live in [aiToolsModule].
 *
 * Navigation entries (navigation{}) live in platform-specific sources:
 * - androidMain: TasksNavEntries.kt (Nav3)
 * - jvmMain: TasksNavEntries.kt (Nav3)
 * Both delegate to the ViewModels and Screens defined here.
 */
fun tasksModule(): org.koin.core.module.Module =
    module {
        // ─── Repositories ─────────────────────────────────────────────────────

        single<TaskRepository> {
            TaskRepositoryImpl(
                taskDao = get(),
                textIndex = get(),
                clock = get(),
                currentUser = get(),
                syncRepository = get(),
                unitOfWork = get(),
                dependencyValidator = get(),
            )
        }

        // The batch a bulk fixture writes through. A caller asking for *this* is asking
        // for rows without patches — the distinction the separate port exists to make
        // visible (ADR 2026-11-24-the-seed-writes-its-rows-without-a-patch).
        single<SeedTaskWriter> { SeedTaskDaoWriter(taskDao = get(), currentUser = get(), unitOfWork = get()) }

        single<DependencyValidator> { DependencyValidatorImpl(get(), get<ProfileAwareCurrentUser>()) }

        single { RecurrenceCalculator }

        single<ArchiveRepository> { TaskDaoArchiveRepositoryImpl(get(), get(), get(), get(), get()) }

        single<ChecklistRepository> { ChecklistRepositoryImpl(get(), get(), get()) }

        // Two arguments, not three. The third was a `clock` parameter that
        // `SavedSearchRepositoryImpl` declared and never read (#192); `get()` was
        // resolving a `Clock` and handing it to a field nothing read, so removing it
        // changed no behaviour and made the Koin graph match the constructor.
        single<SavedSearchRepository> { SavedSearchRepositoryImpl(get(), get()) }

        // ─── Time tracking ──────────────────────────────────────────────────
        single<com.singularity.todo.feature.timetracking.domain.port.TimeTrackingRepository> {
            com.singularity.todo.feature.timetracking.data.TimeTrackingRepositoryImpl(
                get(),
                get(),
                get<ProfileAwareCurrentUser>(),
                get(),
            )
        }

        // ─── Use Cases ──────────────────────────────────────────────────────

        factory { CreateTaskUseCase(get(), get(), get()) }
        factory { CreateRecurringTaskUseCase(get(), get(), get(), get(), get()) }
        // Bound as the *interface*, which is the only shape anything asks for:
        // `TaskCreateDeps.createFromDraft` takes `CreateTaskFromDraft`, and no
        // production or test consumer resolves the concrete use case out of Koin —
        // the use-case tests construct it directly. The interface is the seam a
        // failing-save test replaces, and binding the concrete class would leave
        // that seam with nothing to substitute.
        factory<CreateTaskFromDraft> {
            CreateTaskFromDraftUseCase(
                repo = get(),
                clock = get(),
                // The owners of the task's schedule — the same bundle the task
                // detail writes its reminders through, so a reminder created from
                // a draft is written by the same owners as a reminder set on a
                // task that already exists.
                scheduling = get(),
                currentUser = get(),
                checklistRepository = get(),
                attachmentRepository = get(),
                unitOfWork = get(),
                materialize = get(),
            )
        }
        factory { UpdateTaskUseCase(get(), get()) }
        factory { MaterializeRecurringSeriesUseCase(get(), get(), get()) }
        factory { StartRecurringSeriesUseCase(get(), get(), get(), get()) }
        factory { UpdateTaskSeriesUseCase(get(), get(), get()) }
        factory { DetachTaskFromSeriesUseCase(get()) }
        factory { MergeTaskSeriesUseCase(get()) }
        factory { CompleteRecurringTaskUseCase(get(), get(), get(), get(), get(), get()) }
        factory { RepairRecurringSeriesUseCase(get(), get(), get(), get(), get()) }
        factoryOf(::TaskMutationsUseCase)

        // The writer that owns task draft writes that may outlive an entry.
        //
        // A single, and narrowly scoped: it is the only long-lived thing the task
        // drafts know about. Its scope owns the write that an entry's disposal asks
        // for — that write outlives the entry, so it cannot ride on the entry's
        // ViewModel scope (#3292) — and its queues keep a delayed write from landing
        // after the newer edit of a detail opened in the meantime. Task Create uses
        // the same writer for the discard clear, which has to survive the navigation
        // the discard asks for (#3380).
        single {
            TaskDraftWriter(
                createBackgroundScope(crashReportingFailureHandler(get())),
            )
        }

        // The context the task detail's slots share: the clock, and how long a
        // keystroke waits before it is written.
        //
        // A binding of its own so that a test can give the slots a different
        // debounce window. A test that has to prove the *disposal* wrote the draft
        // cannot let the debounce write it first — and a debounce it cannot reach
        // is the only way to say that.
        single { TaskContextDeps(clock = get()) }

        // The owners of a task's schedule: the zone its dates are read in, and the
        // four owners a reminder is written through.
        //
        // One binding, so the task detail and the task create write their
        // reminders through the same owners — and through the same lock, which is
        // what makes a reminder written by one of them serial with a reminder
        // written by the other.
        single {
            TaskSchedulingDeps(
                reminderRepo = get(),
                reminderScheduler = get(),
                reminderMutationCoordinator = get(),
                reminderCleanup = get(),
                timeZoneProvider = get(),
                notifier = get(),
            )
        }

        // The rule of opening a task: it brings its closed project back with it.
        factory { TaskReopenUseCase(get(), get(), get()) }

        factory {
            SearchUseCase(
                get(),
                get(),
                get(),
                get(),
                get(),
                get(),
            )
        }

        single<TagLookup> { DaoTagLookup(get()) }
        single<ProjectLookup> { DaoProjectLookup(get()) }
        single<SearchQueryResolver> {
            DefaultSearchQueryResolver(get(), get(), get(), get())
        }

        // PomodoroTimer is registered in platform-specific modules:
        // - androidMain: AndroidPomodoroTimer(get(), get(), get())
        // - jvmMain: JvmPomodoroTimer()

        // ─── Ports ──────────────────────────────────────────────────────────

        single<AttachmentSaver> { AttachmentSaverImpl(get()) }

        // ─── ViewModels ─────────────────────────────────────────────────────

        viewModel { (route: com.singularity.todo.feature.nav.TasksRoute.Detail) ->
            TaskDetailCoordinator(
                deps =
                    TaskDetailDeps(
                        core =
                            TaskCoreDeps(
                                taskRepo = get(),
                                updateTask = get(),
                                createTask = get(),
                                completeRecurring = get(),
                                completion = get(),
                                updateSeries = get(),
                                detachFromSeries = get(),
                                startRecurringSeries = get(),
                            ),
                        children =
                            TaskChildrenDeps(
                                checklistRepository = get(),
                                attachmentsRepo = get(),
                                projectsRepo = get(),
                                tagsRepo = get(),
                            ),
                        scheduling =
                            get(),
                        collaboration =
                            TaskCollaborationDeps(
                                notesRepo = get(),
                                timeTrackingRepo = get(),
                                currentUser = get<ProfileAwareCurrentUser>(),
                                linkRepo = get(),
                                proposals = get(),
                                applyProposal = get(),
                                editProposal = get(),
                            ),
                        ai =
                            TaskAiDeps(
                                refineTask = get(),
                                generateDescription = get(),
                                generateChecklist = get(),
                                decomposeTask = get(),
                                pickTime = get(),
                                firstStep = get(),
                            ),
                        context = get(),
                        // The title's link preview. Bound as the repository the slot
                        // reads; the screen asks for one only when the task detail has
                        // an address in its title.
                        linkPreview = get(),
                    ),
                taskId = route.taskId,
                sourceViewId = route.sourceViewId,
                crashReporter = get(),
                // The draft is flushed by the disposal that destroys this screen, so
                // the write belongs to the writer and not to the ViewModel (#3292).
                writer = get(),
            )
        }

        // One parameter, one value. This used to destructure four arguments —
        // `(initialDueDate, draftKey, initialProjectId, initialTagIds)` — supplied
        // positionally by `TaskCreateScreen`, in another module. Koin matches by
        // order and type and not by name, so swapping two of them compiled, kept
        // every unit test green, and failed inside this graph at runtime, on a
        // device. `TaskCreateSeed` closes the seam: there is nothing left to
        // reorder, and its fields are named on both sides.
        //
        // Its `initialProjectId`/`initialTagIds` are the agenda drill-down seed
        // (#1952/#1958): a task created from a project's or a tag's task list
        // belongs to that list, rather than arriving unseeded as it did from the
        // Inbox branch.
        viewModel { (seed: com.singularity.todo.feature.tasks.domain.state.TaskCreateSeed) ->
            TaskCreateViewModel(
                deps =
                    TaskCreateDeps(
                        createFromDraft = get(),
                        logger = Logger.withTag("TaskCreate"),
                        draftStore = get(),
                        writer = get(),
                    ),
                initialDueDate = seed.initialDueDate,
                draftKey = seed.draftKey,
                initialProjectId = seed.initialProjectId,
                initialTagIds = seed.initialTagIds,
                crashReporter = get(),
            )
        }

        viewModel { ArchiveViewModel(archiveRepo = get(), taskRepo = get(), crashReporter = get()) }

        viewModel<StatisticsViewModel> {
            StatisticsViewModel(
                deps =
                    StatisticsDeps(
                        taskRepository = get(),
                        timeTrackingRepo = get(),
                        projectsRepo = get(),
                        currentUser = get(),
                        clock = get(),
                        settingsRepository = get(),
                        timeZone = get(),
                    ),
                crashReporter = get(),
            )
        }

        viewModel<SearchViewModel> {
            SearchViewModel(
                searchUseCase = get(),
                savedSearchRepo = get(),
                taskRepo = get(),
                projectRepo = get(),
                clock = get(),
                crashReporter = get(),
            )
        }

        // ─── Deep link ──────────────────────────────────────────────────────
        // The task link is owned by this feature: it declares the URI template and
        // the mapping to the task detail screen. The registry that collects the
        // links lives in `feature/nav/deeplink`.
        single { TaskDeepLink() }
    }
