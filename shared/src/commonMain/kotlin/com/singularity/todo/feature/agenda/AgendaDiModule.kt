package com.singularity.todo.feature.agenda

import co.touchlab.kermit.Logger
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.schedule.GreetingSettingsRepository
import com.singularity.todo.core.schedule.WorkScheduleSettingsRepository
import com.singularity.todo.feature.agenda.data.DataStoreDateGroupingSettingsRepository
import com.singularity.todo.feature.agenda.data.SavedAgendaViewsRepositoryImpl
import com.singularity.todo.feature.agenda.domain.model.AgendaDefinition
import com.singularity.todo.feature.agenda.domain.port.DateGroupingSettingsRepository
import com.singularity.todo.feature.agenda.domain.port.SavedAgendaViewsRepository
import com.singularity.todo.feature.agenda.presentation.nav.AgendaDeepLink
import com.singularity.todo.feature.agenda.presentation.viewmodel.AgendaDeps
import com.singularity.todo.feature.agenda.presentation.viewmodel.AgendaViewModel
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaDeps
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListDeps
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaListViewModel
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaScreenMode
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaSeedStore
import com.singularity.todo.feature.agenda.presentation.viewmodel.SavedAgendaViewModel
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.reminders.ReminderMutationCoordinator
import com.singularity.todo.feature.reminders.ReminderScheduler
import com.singularity.todo.feature.reminders.domain.port.ReminderRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.MergeTaskSeriesUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskMutationsUseCase
import com.singularity.todo.feature.tasks.domain.usecase.TaskReopenUseCase
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * DI module for the Agenda feature.
 *
 * Provides [AgendaViewModel] for each [AgendaDefinition] variant (Inbox, Today, Upcoming, etc.).
 * The [AgendaDefinition] is a runtime parameter — hence [viewModel] with lambda syntax.
 *
 * ## Usage
 *
 * Inject `AgendaViewModel` for a specific preset:
 * ```kotlin
 * val vm: AgendaViewModel = koinViewModel { parametersOf(AgendaPresets.Inbox) }
 * ```
 */
fun agendaModule(): Module =
    module {
        // ─── Repository ─────────────────────────────────────────────────────

        single<SavedAgendaViewsRepository> { SavedAgendaViewsRepositoryImpl(get(), get(), get(), get()) }

        single<DateGroupingSettingsRepository> {
            DataStoreDateGroupingSettingsRepository(get(), get<ProfileAwareCurrentUser>().scopedUserId)
        }

        // ─── Seed store for SavedAgenda Create ────────────────────────────────

        singleOf(::SavedAgendaSeedStore)

        // ─── AgendaViewModel (definition and isTodayTab are runtime params) ──

        viewModel { (definition: AgendaDefinition, isTodayTab: Boolean) ->
            AgendaViewModel(
                deps =
                    AgendaDeps(
                        taskRepo = get<TaskRepository>(),
                        clock = get<Clock>(),
                        timeZone = get<TimeZoneProvider>(),
                        logger = Logger.withTag("Agenda"),
                        draftStore = get<DraftStore>(),
                        reminderScheduler = get<ReminderScheduler>(),
                        reminderRepo = get<ReminderRepository>(),
                        reminderMutationCoordinator = get<ReminderMutationCoordinator>(),
                        currentUser = get<ProfileAwareCurrentUser>(),
                        taskMutations = get<TaskMutationsUseCase>(),
                        completion = get<TaskReopenUseCase>(),
                        mergeSeries = get<MergeTaskSeriesUseCase>(),
                        workScheduleSettings = get<WorkScheduleSettingsRepository>(),
                        greetingSettings = get<GreetingSettingsRepository>(),
                        dateGrouping = get(),
                        projectsRepository = get(),
                    ),
                definition = definition,
                crashReporter = get(),
                isTodayTab = isTodayTab,
            )
        }

        // ─── SavedAgendaListViewModel (no runtime params) ────────────────────
        // Note: viewModelOf does not work here — two-constructor testable-VM pattern
        // creates constructor ambiguity. Use explicit viewModel {} block.
        viewModel {
            SavedAgendaListViewModel(
                deps =
                    SavedAgendaListDeps(
                        repo = get(),
                        profileRepo = get(),
                        currentUser = get<ProfileAwareCurrentUser>(),
                    ),
                crashReporter = get(),
            )
        }

        // ─── SavedAgendaViewModel (runtime param: SavedAgendaScreenMode) ───────

        viewModel { (mode: SavedAgendaScreenMode) ->
            SavedAgendaViewModel(
                deps =
                    SavedAgendaDeps(
                        repo = get(),
                        clock = get<Clock>(),
                        log = Logger.withTag("SavedAgenda"),
                    ),
                mode = mode,
                seedStore = get(),
                crashReporter = get(),
            )
        }

        // ─── Deep link ──────────────────────────────────────────────────────
        // The saved-view link is owned by this feature: it declares the URI template
        // and the mapping to the saved-view editor. The registry that collects the
        // links lives in `feature/nav/deeplink`.
        single { AgendaDeepLink() }
    }
