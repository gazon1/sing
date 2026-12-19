@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.performTextInput
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.nav.ProjectsRoute
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.usecase.CloseProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.nav.LocalProjectsNavigator
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.projects.presentation.state.ProjectDetailUiState
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailViewModel
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotificationsSettingsRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectRemindersRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagGroupRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.testReminderCleanup
import com.singularity.todo.test.helpers.ScreenWithOwners
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Lifecycle regression for the project detail screen.
 *
 * The screen flushes bridged text fields and writes the draft on the way out. Both
 * must survive an immediate leave that also destroys the ViewModel: the user typed,
 * navigated away in the same frame, and the screen is gone before a debounced write
 * could land.
 */
@Tag("slow")
@Tag("slow:compose")
class ProjectDetailContentFlushTest {
    @Test
    fun `both fields survive immediate leave and ViewModel destruction`() =
        runIsolatedComposeTest {
            val now = Instant.parse("2026-12-01T12:00:00Z")
            val dispatcher = Dispatchers.Unconfined
            val currentUser = FakeProfileAwareCurrentUser(initialUserId = USER_ID, dispatcher = dispatcher)
            val projectsRepo =
                FakeProjectsRepository(currentUser = currentUser).also { repo ->
                    repo.seed(
                        Project(
                            id = PROJECT_ID,
                            name = "Original",
                            color = 0xFF2196F3.toInt(),
                            description = "Desc",
                            createdAt = now,
                            updatedAt = now,
                            userId = USER_ID,
                        ),
                    )
                }
            val taskRepo = FakeTaskRepository()
            val clock = FakeClock(now)
            val vmJob = SupervisorJob()
            val writerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val vmScope = AutoCloseableCoroutineScope(SupervisorJob(vmJob) + dispatcher)
            val coordinator = ProjectWriteCoordinator(writerScope)
            val vm =
                newViewModel(
                    projectRepo = projectsRepo,
                    baseRepo = projectsRepo,
                    taskRepo = taskRepo,
                    coordinator = coordinator,
                    clock = clock,
                    currentUser = currentUser,
                    writerScope = writerScope,
                    vmScope = vmScope,
                )

            var visible by mutableStateOf(true)
            setContent {
                if (visible) {
                    CompositionLocalProvider(
                        LocalProjectsNavigator provides
                            ProjectsNavigator(
                                backStack = androidx.navigation3.runtime.NavBackStack(ProjectsRoute.List),
                                onExitGraph = {},
                            ),
                    ) {
                        ScreenWithOwners {
                            ProjectDetailContent(viewModel = vm)
                        }
                    }
                }
            }

            waitForIdle()
            val s = vm.stateFlow.value
            assertTrue(s is ProjectDetailUiState.Content, "expected Content, got $s")
            awaitTag(TestTags.PROJECT_DETAIL_NAME_INPUT).performTextInput("!")
            awaitTag(TestTags.PROJECT_DETAIL_DESCRIPTION_INPUT).performTextInput("!")

            // Leave immediately, then destroy the VM before any debounced write.
            visible = false
            waitForIdle()
            ViewModelStore().apply {
                put("project-detail", vm)
                clear()
            }
            waitForIdle()

            val stored = projectsRepo.observe(PROJECT_ID).filterNotNull().first()
            assertEquals("Original!", stored.name)
            assertEquals("Desc!", stored.description)
        }

    @Test
    fun `back flushes last char and stays when repo refuses write`() =
        runIsolatedComposeTest {
            val now = Instant.parse("2026-12-01T12:00:00Z")
            val dispatcher = Dispatchers.Unconfined
            val currentUser = FakeProfileAwareCurrentUser(initialUserId = USER_ID, dispatcher = dispatcher)
            val baseRepo =
                FakeProjectsRepository(currentUser = currentUser).also { repo ->
                    repo.seed(
                        Project(
                            id = PROJECT_ID,
                            name = "Original",
                            color = 0xFF2196F3.toInt(),
                            description = "Desc",
                            createdAt = now,
                            updatedAt = now,
                            userId = USER_ID,
                        ),
                    )
                }
            val failingRepo =
                object : ProjectsRepository by baseRepo {
                    override suspend fun updateNameAndDescription(
                        id: ProjectId,
                        name: String,
                        description: String?,
                        updatedAt: Long,
                    ): Result<Unit> = Result.failure(IllegalStateException("repo refusal"))
                }
            val taskRepo = FakeTaskRepository()
            val clock = FakeClock(now)
            val vmJob = SupervisorJob()
            val writerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val vmScope = AutoCloseableCoroutineScope(SupervisorJob(vmJob) + dispatcher)
            val coordinator = ProjectWriteCoordinator(writerScope)
            val vm =
                newViewModel(
                    projectRepo = failingRepo,
                    baseRepo = baseRepo,
                    taskRepo = taskRepo,
                    coordinator = coordinator,
                    clock = clock,
                    currentUser = currentUser,
                    writerScope = writerScope,
                    vmScope = vmScope,
                )
            var backCalls = 0
            val nav =
                object : ProjectsNavigator(
                    backStack = androidx.navigation3.runtime.NavBackStack(ProjectsRoute.List),
                    onExitGraph = {},
                ) {
                    override fun back() {
                        backCalls++
                    }
                }

            setContent {
                CompositionLocalProvider(LocalProjectsNavigator provides nav) {
                    ScreenWithOwners {
                        ProjectDetailContent(viewModel = vm)
                    }
                }
            }

            waitForIdle()
            awaitTag(TestTags.PROJECT_DETAIL_NAME_INPUT).performTextInput("!")
            clickTag(TestTags.TOP_BAR_BACK_BUTTON)
            waitForIdle()

            assertEquals(0, backCalls)
            assertEquals(
                "Original",
                baseRepo
                    .observe(PROJECT_ID)
                    .filterNotNull()
                    .first()
                    .name,
            )
        }

    /**
     * The ViewModel under test.
     *
     * [projectRepo] is the repository the screen writes through — the refusing one in the
     * second test. [baseRepo] is the seeded one the delete and close paths use.
     */
    private fun newViewModel(
        projectRepo: ProjectsRepository,
        baseRepo: ProjectsRepository,
        taskRepo: TaskRepository,
        coordinator: ProjectWriteCoordinator,
        clock: FakeClock,
        currentUser: ProfileAwareCurrentUser,
        writerScope: CoroutineScope,
        vmScope: AutoCloseableCoroutineScope,
    ): ProjectDetailViewModel =
        ProjectDetailViewModel(
            projectId = PROJECT_ID,
            projectRepo = projectRepo,
            taskRepo = taskRepo,
            tagGroupRepo = FakeTagGroupRepository(currentUser),
            deleteProject = DeleteProjectUseCase(baseRepo, taskRepo),
            closeProject =
                CloseProjectUseCase(
                    projectRepo = baseRepo,
                    taskRepo = taskRepo,
                    clock = clock,
                    unitOfWork = FakeUnitOfWork(),
                    coordinator = coordinator,
                ),
            updateProject = UpdateProjectUseCase(projectRepo, clock, coordinator),
            updateTask = UpdateTaskUseCase(taskRepo, clock),
            createTaskUseCase = CreateTaskUseCase(taskRepo, clock, currentUser),
            projectReminders = FakeProjectRemindersRepository(),
            reminderCleanup = testReminderCleanup(),
            notificationsSettings = FakeNotificationsSettingsRepository(),
            recentEmojiStore = RecentEmojiStore(InMemoryPreferencesDataStore(), scope = writerScope),
            clock = clock,
            scope = vmScope,
            writeCoordinator = coordinator,
        )

    private companion object {
        val PROJECT_ID = ProjectId("p1")
        val USER_ID = UserId("u1")
    }
}

private class InMemoryPreferencesDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
    private val state = MutableStateFlow(initial)

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        val updated = transform(state.value)
        state.value = updated
        return state.value
    }
}
