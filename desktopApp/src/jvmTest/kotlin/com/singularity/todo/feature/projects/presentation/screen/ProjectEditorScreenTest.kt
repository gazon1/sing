@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.projects.presentation.screen

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.projects.domain.state.ProjectEditorIntent
import com.singularity.todo.feature.projects.domain.usecase.CreateProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectEditorViewModel
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Tag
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
