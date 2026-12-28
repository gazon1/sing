package com.singularity.todo.core.di

import co.touchlab.kermit.Logger
import com.singularity.todo.core.adk.AdkCompletionPort
import com.singularity.todo.core.adk.AdkModelCatalog
import com.singularity.todo.core.adk.AdkProvider
import com.singularity.todo.core.adk.AdkRunAssembly
import com.singularity.todo.core.adk.AdkSessionService
import com.singularity.todo.core.adk.AdkTextGen
import com.singularity.todo.core.adk.graph.AdkTaskDecompositionWorkflow
import com.singularity.todo.core.ai.AppTool
import com.singularity.todo.core.llm.ModelCatalogPort
import com.singularity.todo.core.llm.ModelResolver
import com.singularity.todo.core.llm.SettingsModelResolver
import com.singularity.todo.core.llm.contract.CompletionPort
import com.singularity.todo.core.observability.RoomUsageRecorder
import com.singularity.todo.core.security.ProfileAwareSecureStorage
import com.singularity.todo.core.settings.SettingsRepository
import com.singularity.todo.feature.ai.TextGenPort
import com.singularity.todo.feature.ai.chat.ChatViewModel
import com.singularity.todo.feature.ai.chat.UsageRecordingTextGen
import com.singularity.todo.feature.ai.decomposition.TaskDecompositionWorkflow
import com.singularity.todo.feature.ai.tools.AdrStorage
import com.singularity.todo.feature.ai.tools.ClusterNotesTool
import com.singularity.todo.feature.ai.tools.ClusterTasksTool
import com.singularity.todo.feature.ai.tools.CreateNoteTool
import com.singularity.todo.feature.ai.tools.CreateProjectTool
import com.singularity.todo.feature.ai.tools.CreateTagTool
import com.singularity.todo.feature.ai.tools.CreateTaskTool
import com.singularity.todo.feature.ai.tools.DecomposeAndCreateTool
import com.singularity.todo.feature.ai.tools.DecomposeTaskTool
import com.singularity.todo.feature.ai.tools.DeleteNoteTool
import com.singularity.todo.feature.ai.tools.DeleteProjectTool
import com.singularity.todo.feature.ai.tools.DeleteTagTool
import com.singularity.todo.feature.ai.tools.DeleteTaskTool
import com.singularity.todo.feature.ai.tools.ExtractActionsTool
import com.singularity.todo.feature.ai.tools.FirstStepTool
import com.singularity.todo.feature.ai.tools.GenerateChecklistTool
import com.singularity.todo.feature.ai.tools.GenerateDescriptionTool
import com.singularity.todo.feature.ai.tools.GetDailyNoteTool
import com.singularity.todo.feature.ai.tools.GetKnowledgeBriefTool
import com.singularity.todo.feature.ai.tools.GetNoteTool
import com.singularity.todo.feature.ai.tools.GetProjectTool
import com.singularity.todo.feature.ai.tools.GetTaskTool
import com.singularity.todo.feature.ai.tools.ImproveNoteTool
import com.singularity.todo.feature.ai.tools.ListAdrsTool
import com.singularity.todo.feature.ai.tools.ListLinkedTasksTool
import com.singularity.todo.feature.ai.tools.ListOpenDeferredTool
import com.singularity.todo.feature.ai.tools.ListProjectsTool
import com.singularity.todo.feature.ai.tools.ListTasksTool
import com.singularity.todo.feature.ai.tools.PickTimeTool
import com.singularity.todo.feature.ai.tools.ProjectReviewTool
import com.singularity.todo.feature.ai.tools.ReadAdrTool
import com.singularity.todo.feature.ai.tools.RefineTaskTool
import com.singularity.todo.feature.ai.tools.RewriteNoteTool
import com.singularity.todo.feature.ai.tools.SearchDecisionsTool
import com.singularity.todo.feature.ai.tools.SearchDocsTool
import com.singularity.todo.feature.ai.tools.SearchTasksTool
import com.singularity.todo.feature.ai.tools.SmartRewriteTool
import com.singularity.todo.feature.ai.tools.SuggestTagsTool
import com.singularity.todo.feature.ai.tools.SummarizeNoteTool
import com.singularity.todo.feature.ai.tools.UpdateAdrTool
import com.singularity.todo.feature.ai.tools.UpdateNoteTool
import com.singularity.todo.feature.ai.tools.UpdateProjectTool
import com.singularity.todo.feature.ai.tools.UpdateTaskTool
import com.singularity.todo.feature.ai.tools.WeeklyPlanTool
import com.singularity.todo.feature.ai.tools.WriteAdrTool
import com.singularity.todo.feature.ai.tools.WriteTaskProposalTool
import com.singularity.todo.feature.ai.usage.AiUsageViewModel
import com.singularity.todo.feature.ai.use_cases.DecomposeTaskUseCase
import com.singularity.todo.feature.ai.use_cases.ExtractActionsUseCase
import com.singularity.todo.feature.ai.use_cases.FirstStepUseCase
import com.singularity.todo.feature.ai.use_cases.GenerateChecklistUseCase
import com.singularity.todo.feature.ai.use_cases.GenerateDescriptionUseCase
import com.singularity.todo.feature.ai.use_cases.ImproveNoteUseCase
import com.singularity.todo.feature.ai.use_cases.PickTimeUseCase
import com.singularity.todo.feature.ai.use_cases.ProjectReviewUseCase
import com.singularity.todo.feature.ai.use_cases.RefineTaskUseCase
import com.singularity.todo.feature.ai.use_cases.RewriteNoteUseCase
import com.singularity.todo.feature.ai.use_cases.SuggestTagsUseCase
import com.singularity.todo.feature.ai.use_cases.SummarizeNoteUseCase
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.profile.ProfileSwitcherViewModel
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectsViewModel
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import kotlinx.coroutines.flow.first
import org.koin.core.module.Module
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import kotlin.time.Clock

/**
 * Android actual for [aiToolsModule].
 *
 * Combines all shared AI bindings with the Android-specific
 * model transport and LLM into a single module (no `includes()` to avoid child-scope
 * isolation in Koin 4).
 */
actual fun aiToolsModule(): Module =
    module {
        // ─── Profile-aware secure storage for AI ────────────────────────────────

        // Interface bindings stay as explicit lambdas: `factoryOf(::Impl)` binds the concrete
        // type, so it cannot express `factory<ProfileAwareSecureStorage> { … }` or
        // `factory<ProfileAwareSecureStorage> { … }` below. `ImproveNoteUseCase(tool = …)` keeps its
        // named argument for the same reason — `factoryOf` passes positionally only.
        factory<ProfileAwareSecureStorage> {
            ProfileAwareSecureStorage(get(), get())
        }

        // ─── AI Service ───

        single<TextGenPort> {
            val currentUser = get<ProfileAwareCurrentUser>()
            val delegate =
                AdkTextGen(
                    modelCatalog = get(),
                    provider = get(),
                    settings = get(),
                    allTools = get(),
                    remoteConfigPort = get(),
                    sessions = get(),
                    conversationOwner = { currentUser.liveScopedUserId.first().value },
                    // The recorder is optional so that a graph without a platform module — the
                    // shared test harness — still resolves. In the application the platform
                    // module binds it, and the in-app agent records every tool it calls.
                    toolCallRecorder = getOrNull(),
                )
            UsageRecordingTextGen(
                delegate = delegate,
                usageRecorder = get(),
                currentUser = currentUser,
                clock = get<Clock>(),
            )
        }

        // ─── Model transport ───────────────────────────────────────────────────────

        // The transport is ADK's own OpenAI-compatible integration. The provider
        // resolves its configuration per call: the API key belongs to the active
        // profile, the URL and the model to the settings, and both change while the
        // app runs.
        single<AdkProvider> {
            AdkProvider(
                secureStorage = get<ProfileAwareSecureStorage>(),
                settings = get<SettingsRepository>(),
            )
        }

        single<CompletionPort> { AdkCompletionPort(provider = get()) }

        // ─── Token Usage Tracking ───

        singleOf(::RoomUsageRecorder)

        viewModel {
            ChatViewModel(
                log = Logger.withTag("ChatViewModel"),
                agent = get(),
                idGen = get(),
                crashReporter = get(),
                surfaces = get(),
                conversationRepository = get(),
                unitOfWork = get(),
                clock = get(),
            )
        }
        viewModel { AiUsageViewModel(usageRecorder = get(), profileRepository = get(), crashReporter = get()) }
        viewModel { ProfileSwitcherViewModel(profileRepository = get(), crashReporter = get(), clock = get()) }

        // ─── AI Use Cases ───

        factoryOf(::RefineTaskUseCase)
        factoryOf(::FirstStepUseCase)
        factoryOf(::GenerateDescriptionUseCase)
        factoryOf(::DecomposeTaskUseCase)
        factoryOf(::GenerateChecklistUseCase)
        factoryOf(::PickTimeUseCase)
        factory { ImproveNoteUseCase(tool = get<ImproveNoteTool>()) }
        factoryOf(::SummarizeNoteUseCase)
        factoryOf(::ExtractActionsUseCase)
        // Explicit lambda, not `factoryOf(::RewriteNoteUseCase)`: the use case takes the
        // `TypedTool` *interface*, and `factoryOf` resolves a constructor parameter by its
        // declared type — which erases to the raw `TypedTool`, for which nothing is bound.
        // The definition therefore threw `NoDefinitionFoundException` every time the note
        // editor was opened, and `getOrNull` does not swallow that: it swallows a missing
        // *definition*, not a definition that fails to be created. Same shape as
        // `ImproveNoteUseCase` above.
        factory { RewriteNoteUseCase(tool = get<RewriteNoteTool>()) }
        factoryOf(::SuggestTagsUseCase)
        factoryOf(::ProjectReviewUseCase)

        // ─── AI Tools ───

        factoryOf(::RefineTaskTool)
        factoryOf(::SmartRewriteTool)
        factoryOf(::GenerateDescriptionTool)
        factoryOf(::DecomposeTaskTool)
        factoryOf(::FirstStepTool)
        factoryOf(::DecomposeAndCreateTool)
        factoryOf(::GenerateChecklistTool)
        factoryOf(::PickTimeTool)
        factoryOf(::ClusterTasksTool)
        factoryOf(::ClusterNotesTool)
        factoryOf(::ProjectReviewTool)
        factoryOf(::WeeklyPlanTool)
        factoryOf(::ImproveNoteTool)
        factoryOf(::SummarizeNoteTool)
        factoryOf(::ExtractActionsTool)
        factoryOf(::RewriteNoteTool)
        factoryOf(::SuggestTagsTool)
        factoryOf(::GetNoteTool)
        factoryOf(::GetDailyNoteTool)
        factoryOf(::GetKnowledgeBriefTool)
        factoryOf(::GetProjectTool)
        factoryOf(::GetTaskTool)
        factoryOf(::ListLinkedTasksTool)
        factoryOf(::ListTasksTool)
        factoryOf(::WriteTaskProposalTool)
        factoryOf(::SearchTasksTool)
        factoryOf(::CreateTaskTool)
        factoryOf(::UpdateTaskTool)
        factory { DeleteTaskTool(get<ProposalRepository>(), get<ProfileAwareCurrentUser>(), get<Clock>()) }
        factoryOf(::CreateNoteTool)
        factoryOf(::UpdateNoteTool)
        factory { DeleteNoteTool(get<ProposalRepository>(), get<ProfileAwareCurrentUser>(), get<Clock>()) }
        factoryOf(::CreateProjectTool)
        factoryOf(::UpdateProjectTool)
        // Registered on both platforms, and the Android list used to stop here.
        // The README-claims gate caught the consequence (that gate and its script
        // were removed on 2026-10-16): the AI agent on
        // Android could create and update a project but had no tool to read the
        // existing ones or delete one, so a conversation that named a project the
        // user could not see or remove. Both tools take only commonMain
        // dependencies (ProjectsRepository, ProposalRepository, ProfileAwareCurrentUser,
        // Clock), so there was never a platform reason for the gap.
        factory { DeleteProjectTool(get<ProposalRepository>(), get<ProfileAwareCurrentUser>(), get<Clock>()) }
        factoryOf(::ListProjectsTool)
        factoryOf(::CreateTagTool)
        factory { DeleteTagTool(get<ProposalRepository>(), get<ProfileAwareCurrentUser>(), get<Clock>()) }
        // Stateless and shared: it resolves its decisions directory once, at construction.
        single { AdrStorage(get(), get(), get()) }
        factory { ListAdrsTool(get()) }
        factory { ReadAdrTool(get()) }
        factory { WriteAdrTool(get()) }
        factory { UpdateAdrTool(get()) }
        factory { SearchDecisionsTool(get()) }
        factory { SearchDocsTool(get()) }
        factory { ListOpenDeferredTool(get()) }

        // ─── AI tools list for the agent ───

        single<List<AppTool>> {
            listOf(
                get<RefineTaskTool>(),
                get<SmartRewriteTool>(),
                get<GenerateDescriptionTool>(),
                get<DecomposeTaskTool>(),
                get<FirstStepTool>(),
                get<GenerateChecklistTool>(),
                get<PickTimeTool>(),
                get<ClusterTasksTool>(),
                get<ClusterNotesTool>(),
                get<ProjectReviewTool>(),
                get<WeeklyPlanTool>(),
                get<ImproveNoteTool>(),
                get<SummarizeNoteTool>(),
                get<ExtractActionsTool>(),
                get<RewriteNoteTool>(),
                get<SuggestTagsTool>(),
                get<GetNoteTool>(),
                get<GetDailyNoteTool>(),
                get<GetKnowledgeBriefTool>(),
                get<GetProjectTool>(),
                get<GetTaskTool>(),
                get<ListLinkedTasksTool>(),
                get<ListTasksTool>(),
                get<WriteTaskProposalTool>(),
                get<SearchTasksTool>(),
                get<CreateTaskTool>(),
                get<UpdateTaskTool>(),
                get<DeleteTaskTool>(),
                get<CreateNoteTool>(),
                get<UpdateNoteTool>(),
                get<DeleteNoteTool>(),
                get<CreateProjectTool>(),
                get<UpdateProjectTool>(),
                get<DeleteProjectTool>(),
                get<ListProjectsTool>(),
                get<CreateTagTool>(),
                get<DeleteTagTool>(),
                get<ListAdrsTool>(),
                get<ReadAdrTool>(),
                get<WriteAdrTool>(),
                get<UpdateAdrTool>(),
                get<SearchDecisionsTool>(),
                get<SearchDocsTool>(),
                get<ListOpenDeferredTool>(),
                get<DecomposeAndCreateTool>(),
            )
        }

        // ─── ViewModels with nullable AI deps ───────────────────────────────

        viewModel {
            ProjectsViewModel(
                projectRepo = get<ProjectsRepository>(),
                taskRepository = get<TaskRepository>(),
                projectReview = getOrNull(),
                deleteProject = get<DeleteProjectUseCase>(),
                clock = get(),
                crashReporter = get(),
            )
        }

        single<ModelResolver> { SettingsModelResolver(settings = get<SettingsRepository>(), remoteConfig = get()) }

        // The catalogue is asked of the same endpoint the agent talks to, over the app's own
        // HTTP client: one transport, one endpoint, one set of credentials.
        single<ModelCatalogPort> { AdkModelCatalog(get()) }

        // The runtime's memory of the conversations: one store for the whole app.
        single { AdkSessionService(conversations = get(), scope = get()) }

        // The compound operation that breaks a task up. It runs as a graph of typed nodes
        // behind the runtime, and the tool is only the edge the model reaches it through.
        single<TaskDecompositionWorkflow> {
            AdkTaskDecompositionWorkflow(
                completion = get(),
                models = get(),
                proposals = get(),
                currentUser = get(),
                clock = get(),
                // The graph's run belongs to no conversation, so it needs no session store.
                runs = AdkRunAssembly(),
            )
        }

        // ─── Android-specific bindings ───────────────────────────────────────────
    }
