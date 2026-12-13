@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.navigation3.runtime.NavBackStack
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.nav.ProjectsRoute
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.state.ProjectEditorIntent
import com.singularity.todo.feature.projects.domain.usecase.CreateProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.nav.LocalProjectsNavigator
import com.singularity.todo.feature.projects.presentation.nav.ProjectsNavigator
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectEditorViewModel
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.helpers.ScreenWithOwners
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Tag
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

@Tag("slow")
class ProjectEditorScreenTest {
    @Test
    fun `a successful save uses the programmatic navigation callback`() =
        runIsolatedComposeTest {
            var backCalls = 0
            var navigateBackCalls = 0
            val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val currentUser =
                FakeProfileAwareCurrentUser(
                    FakeAuthRepository(initialSession = Session.Anonymous(UserId("test-user"))),
                )
            val repo = FakeProjectsRepository()
            val coordinator = ProjectWriteCoordinator(vmScope)
            val editorScope = AutoCloseableCoroutineScope(vmScope.coroutineContext)
            val viewModel =
                ProjectEditorViewModel(
                    projectId = null,
                    createProject = CreateProjectUseCase(repo, Clock.System, currentUser),
                    updateProject = UpdateProjectUseCase(repo, Clock.System, coordinator),
                    projectsRepo = repo,
                    recentEmojiStore =
                        RecentEmojiStore(
                            ProjectEditorInMemoryPreferencesDataStore(),
                            scope = vmScope,
                        ),
                    scope = editorScope,
                )
            viewModel.onIntent(ProjectEditorIntent.NameChanged("Saved"))

            try {
                setContent {
                    ProjectEditorContent(
                        viewModel = viewModel,
                        onBack = { backCalls++ },
                        onNavigateBack = { navigateBackCalls++ },
                    )
                }

                clickTag(TestTags.PROJECT_EDITOR_SAVE)
                waitUntil(timeoutMillis = 5_000) { navigateBackCalls == 1 }

                assertEquals(0, backCalls, "the save does not go through the user Back callback")
                assertEquals(1, navigateBackCalls, "the successful save leaves exactly once")
            } finally {
                vmScope.cancel()
            }
        }

    /**
     * The screen the shell draws, with the shell's own Back guard in it.
     *
     * The content-level test above proves that a successful save leaves through
     * the programmatic callback. This one proves the other half of the split:
     * a Back press *by the person* while the save is in flight does not leave at
     * all, and the save leaves once when it finishes. The guard lives in the
     * shell, so the test drives the shell — the screen, the ViewModel it resolves
     * and the navigator it navigates are the real ones.
     */
    @Test
    fun `a user back press during a save does not leave the editor`() =
        runIsolatedComposeTest {
            val gate = CompletableDeferred<Unit>()
            val base = FakeProjectsRepository()
            val repo = GatedProjectsRepository(base, gate)
            var backCalls = 0
            val nav =
                object : ProjectsNavigator(
                    backStack = NavBackStack(ProjectsRoute.List),
                    onExitGraph = {},
                ) {
                    override fun back() {
                        backCalls++
                    }
                }
            val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val currentUser =
                FakeProfileAwareCurrentUser(
                    FakeAuthRepository(initialSession = Session.Anonymous(UserId("test-user"))),
                )
            val coordinator = ProjectWriteCoordinator(vmScope)
            val editorScope = AutoCloseableCoroutineScope(vmScope.coroutineContext)
            val editor =
                ProjectEditorViewModel(
                    projectId = null,
                    createProject = CreateProjectUseCase(repo, Clock.System, currentUser),
                    updateProject = UpdateProjectUseCase(repo, Clock.System, coordinator),
                    projectsRepo = repo,
                    recentEmojiStore =
                        RecentEmojiStore(
                            ProjectEditorInMemoryPreferencesDataStore(),
                            scope = vmScope,
                        ),
                    scope = editorScope,
                )

            try {
                setContent {
                    KoinIsolatedContext(
                        koinApplication {
                            modules(
                                module {
                                    viewModel { (projectId: ProjectId?) ->
                                        require(projectId == null) { "the editor opens in create mode" }
                                        editor
                                    }
                                },
                            )
                        },
                    ) {
                        CompositionLocalProvider(LocalProjectsNavigator provides nav) {
                            ScreenWithOwners {
                                ProjectEditorScreen(projectId = null)
                            }
                        }
                    }
                }

                awaitTag(TestTags.PROJECT_EDITOR_NAME_INPUT).performTextInput("Blocked")
                waitUntil(timeoutMillis = 5_000) { editor.stateFlow.value.name.text == "Blocked" }

                // The save starts and does not finish: the repository waits.
                clickTag(TestTags.PROJECT_EDITOR_SAVE)
                waitUntil(timeoutMillis = 5_000) { editor.stateFlow.value.saving }

                // The person presses Back while the save is in flight.
                clickTag(TestTags.PROJECT_EDITOR_BACK)
                waitForIdle()

                assertEquals(
                    0,
                    backCalls,
                    "the save owns the editor until it settles: the person's Back does not leave",
                )
                awaitTag(TestTags.PROJECT_EDITOR_NAME_INPUT)

                // The save finishes, and the editor leaves — once, on its own.
                gate.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { backCalls == 1 }

                assertEquals(1, backCalls, "the successful save leaves exactly once")
            } finally {
                vmScope.cancel()
            }
        }
}

/**
 * A repository whose create write waits for a gate.
 *
 * The gate is what makes the save *in flight* for as long as the test wants it
 * to be: a save that finishes at once is a save that is never observable in the
 * state that matters — the one where the person presses Back.
 */
private class GatedProjectsRepository(
    private val delegate: ProjectsRepository,
    private val gate: CompletableDeferred<Unit>,
) : ProjectsRepository by delegate {
    override suspend fun create(item: Project): Result<Project> {
        gate.await()
        return delegate.create(item)
    }
}

private class ProjectEditorInMemoryPreferencesDataStore(initial: Preferences = emptyPreferences()) :
    DataStore<Preferences> {
    private val state = MutableStateFlow(initial)

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        state.value = transform(state.value)
        return state.value
    }
}
