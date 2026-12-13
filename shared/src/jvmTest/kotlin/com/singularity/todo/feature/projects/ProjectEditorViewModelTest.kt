
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.projects

import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.emoji.Emoji
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.ProjectsDomain
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.state.ProjectEditorIntent
import com.singularity.todo.feature.projects.domain.state.ProjectEditorUiEvent
import com.singularity.todo.feature.projects.domain.usecase.CreateProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.FakePreferencesDataStore
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.screen.ProjectEditorBackAction
import com.singularity.todo.feature.projects.presentation.screen.projectEditorBackAction
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectEditorViewModel
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Smoke tests for [ProjectEditorViewModel] — verify construction and basic intent flow.
 * Detailed save/load tests are out of scope for MR3.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class ProjectEditorViewModelTest {
    private val testUserId = UserId("test-user")
    private val fakeProjectsRepo = FakeProjectsRepository()
    private val fakeCurrentUser =
        FakeProfileAwareCurrentUser(
            FakeAuthRepository(initialSession = Session.Anonymous(testUserId)),
        )

    private fun createVm(
        scope: CoroutineScope,
        projectId: ProjectId? = null,
        recentEmojiStore: RecentEmojiStore = newRecentEmojiStore(scope),
        projectsRepo: ProjectsRepository = fakeProjectsRepo,
    ) = ProjectEditorViewModel(
        projectId = projectId,
        createProject = CreateProjectUseCase(projectsRepo, Clock.System, fakeCurrentUser),
        updateProject =
            UpdateProjectUseCase(
                projectsRepo,
                Clock.System,
                ProjectWriteCoordinator(
                    CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                ),
            ),
        projectsRepo = projectsRepo,
        recentEmojiStore = recentEmojiStore,
        scope = testScope(scope),
    )

    /**
     * A store over a store that answers from memory.
     *
     * The scope is the test's own, so a write lands when the test says so
     * rather than whenever the disk feels like it.
     */
    private fun newRecentEmojiStore(
        scope: CoroutineScope,
        dataStore: FakePreferencesDataStore = FakePreferencesDataStore(),
    ): RecentEmojiStore = RecentEmojiStore(dataStore = dataStore, scope = scope)

    private fun project(id: ProjectId): Project =
        Project(
            id = id,
            name = "Project",
            color = 0xFF2196F3.toInt(),
            description = null,
            icon = null,
            parentId = null,
            isDeleted = false,
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
            userId = testUserId,
        )

    @Test
    fun `initial state has empty name for new project`() =
        runTest {
            val vm = createVm(backgroundScope)
            assertEquals("", vm.stateFlow.value.name.text)
        }

    @Test
    fun `NameChanged updates state`() =
        runTest {
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("My project"))
            assertEquals("My project", vm.stateFlow.value.name.text)
        }

    @Test
    fun `a successful create emits NavigateBack once the write completes`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val repo = BlockingCreateProjectsRepository(gate)
            val vm = createVm(backgroundScope, projectsRepo = repo)
            vm.onIntent(ProjectEditorIntent.NameChanged("Created"))
            vm.onIntent(ProjectEditorIntent.Save)

            val events = mutableListOf<ProjectEditorUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            assertTrue(vm.stateFlow.value.saving, "the editor is saving while the create is suspended")
            gate.complete(Unit)
            runCurrent()
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<ProjectEditorUiEvent.NavigateBack>().size,
                "the successful save emits one NavigateBack",
            )
            job.cancel()
        }

    @Test
    fun `a failed create leaves the editor open and does not emit NavigateBack`() =
        runTest {
            fakeProjectsRepo.createOverride = Result.failure(IllegalStateException("the repo is down"))
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("Failed"))
            vm.onIntent(ProjectEditorIntent.Save)
            runCurrent()

            assertFalse(vm.stateFlow.value.saving, "a failed save is not saving")
            assertNotNull(vm.stateFlow.value.errorMessage, "the failure is visible")
            assertEquals("Failed", vm.stateFlow.value.name.text, "the edit is not lost")
        }

    @Test
    fun `a successful update emits NavigateBack once the write completes`() =
        runTest {
            val projectId = ProjectId("project-1")
            fakeProjectsRepo.seed(project(projectId))
            val vm = createVm(backgroundScope, projectId = projectId)
            runCurrent()

            val events = mutableListOf<ProjectEditorUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(ProjectEditorIntent.NameChanged("Updated"))
            vm.onIntent(ProjectEditorIntent.Save)
            runCurrent()
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<ProjectEditorUiEvent.NavigateBack>().size,
                "the successful update emits one NavigateBack",
            )
            job.cancel()
        }

    @Test
    fun `user back is ignored while saving and keeps the dirty guard after failure`() {
        assertEquals(
            ProjectEditorBackAction.Ignore,
            projectEditorBackAction(isSaving = true, isDirty = true),
            "a user Back during save does not leave the entry",
        )
        assertEquals(
            ProjectEditorBackAction.Ignore,
            projectEditorBackAction(isSaving = true, isDirty = false),
            "a clean entry is still owned by the save until it settles",
        )
        assertEquals(
            ProjectEditorBackAction.ConfirmDiscard,
            projectEditorBackAction(isSaving = false, isDirty = true),
            "after a failed save the edits are still there and Back asks before dropping them",
        )
        assertEquals(
            ProjectEditorBackAction.NavigateBack,
            projectEditorBackAction(isSaving = false, isDirty = false),
            "a clean editor leaves without a prompt",
        )
    }

    // ─── W4: the editor must not keep a private copy of the name rule ──────────

    @Test
    fun `save accepts a name of exactly max length`() =
        runTest {
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("a".repeat(ProjectsDomain.MAX_NAME_LENGTH)))
            vm.onIntent(ProjectEditorIntent.Save)

            assertEquals(null, vm.stateFlow.value.errorMessage)
            assertEquals(1, fakeProjectsRepo.observeAll().first().size)
        }

    @Test
    fun `save rejects a name one character past the limit`() =
        runTest {
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("a".repeat(ProjectsDomain.MAX_NAME_LENGTH + 1)))
            vm.onIntent(ProjectEditorIntent.Save)

            assertNotNull(vm.stateFlow.value.errorMessage)
            assertTrue(fakeProjectsRepo.observeAll().first().isEmpty())
        }

    @Test
    fun `save accepts 50 emoji that measure 100 utf-16 units`() =
        runTest {
            // The case the old private `name.length > 50` check rejected: 50 visible
            // characters, 100 UTF-16 units, under a limit the message states in characters.
            val name = "🎉".repeat(ProjectsDomain.MAX_NAME_LENGTH)
            assertEquals(100, name.length, "precondition: 100 UTF-16 units")

            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged(name))
            vm.onIntent(ProjectEditorIntent.Save)

            assertEquals(null, vm.stateFlow.value.errorMessage)
            assertEquals(1, fakeProjectsRepo.observeAll().first().size)
        }

    @Test
    fun `editor and domain agree on the error for an over-long name`() =
        runTest {
            val name = "🎉".repeat(ProjectsDomain.MAX_NAME_LENGTH + 1)
            val domainError = ProjectsDomain.validateName(name)

            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged(name))
            vm.onIntent(ProjectEditorIntent.Save)

            assertEquals(domainError?.message, vm.stateFlow.value.errorMessage)
        }

    // ─── The recently used emoji ──────────────────────────────────────────────

    @Test
    fun `a picked emoji is remembered`() =
        runTest {
            val store = newRecentEmojiStore(backgroundScope)
            val vm = createVm(backgroundScope, recentEmojiStore = store)

            vm.onIntent(ProjectEditorIntent.IconChanged(Emoji("🎯")))
            runCurrent()

            assertEquals(listOf("🎯"), store.recent.first(), "the picked emoji is the newest one")
        }

    @Test
    fun `a picked emoji is what the saved project stores`() =
        runTest {
            // The picker hands the emoji to `IconChanged`; this is the rest of the
            // user's path — the intent reaches the repository as the project's icon,
            // so the row the tree/card/detail read back carries the same value.
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("My project"))
            vm.onIntent(ProjectEditorIntent.IconChanged(Emoji("🧑‍💻")))
            vm.onIntent(ProjectEditorIntent.Save)

            val saved = fakeProjectsRepo.observeAll().first().single()
            assertEquals(
                Emoji("🧑‍💻"),
                saved.icon,
                "the emoji the picker handed over is what the repository stores",
            )
            assertEquals(Emoji("🧑‍💻"), vm.stateFlow.value.icon)
        }

    /**
     * A composed sequence is what the saved project stores.
     *
     * The picker hands the icon over as a string of code points, and this is
     * the rest of that path: the sequence reaches the repository unchanged, so
     * what a project stores is what the user saw in the field. The value here
     * is a ZWJ family — seven code points that a boundary that normalizes,
     * splits or drops a code point would change on the way through.
     *
     * The free-text value is pinned one link further up, by the picker's own
     * tests on both platforms (`IconPickerCustomEmojiTest` on the desktop,
     * `IconPickerCustomInputTest` on Android): the field holds "rocket ship"
     * with its inner space, and hands that back unchanged. This test is about
     * the link between the picker and the repository, and the sibling test
     * above it covers that link for a picked emoji.
     */
    @Test
    fun `a composed sequence is what the saved project stores`() =
        runTest {
            val vm = createVm(backgroundScope)
            vm.onIntent(ProjectEditorIntent.NameChanged("My project"))
            vm.onIntent(ProjectEditorIntent.IconChanged(Emoji("👨‍👩‍👧‍👦")))
            vm.onIntent(ProjectEditorIntent.Save)

            val saved = fakeProjectsRepo.observeAll().first().single()
            assertEquals(
                Emoji("👨‍👩‍👧‍👦"),
                saved.icon,
                "the sequence the picker handed over is what the repository stores",
            )
            assertEquals(Emoji("👨‍👩‍👧‍👦"), vm.stateFlow.value.icon)
        }

    @Test
    fun `no icon at all is not remembered`() =
        runTest {
            val store = newRecentEmojiStore(backgroundScope)
            val vm = createVm(backgroundScope, recentEmojiStore = store)

            vm.onIntent(ProjectEditorIntent.IconChanged(null))
            runCurrent()

            assertEquals(emptyList(), store.recent.first(), "picking nothing is not a pick")
        }

    @Test
    fun `a failing write does not keep the icon from being applied`() =
        runTest {
            val store =
                newRecentEmojiStore(
                    backgroundScope,
                    FakePreferencesDataStore(onUpdate = { throw IOException("the disk is full") }),
                )
            val vm = createVm(backgroundScope, recentEmojiStore = store)

            vm.onIntent(ProjectEditorIntent.IconChanged(Emoji("🎯")))
            runCurrent()

            assertEquals(Emoji("🎯"), vm.stateFlow.value.icon, "the icon was applied anyway")
        }

    @Test
    fun `a slow write does not keep the icon from being applied`() =
        runTest {
            val store =
                newRecentEmojiStore(
                    backgroundScope,
                    FakePreferencesDataStore(onUpdate = {
                        delay(5_000)
                        it
                    }),
                )
            val vm = createVm(backgroundScope, recentEmojiStore = store)

            vm.onIntent(ProjectEditorIntent.IconChanged(Emoji("🎯")))

            // No waiting: the pick is applied before the write even starts.
            assertEquals(Emoji("🎯"), vm.stateFlow.value.icon, "the icon was applied without the write")
        }
}

/**
 * A projects repository whose create blocks on a gate.
 */
private class BlockingCreateProjectsRepository(
    private val delegate: ProjectsRepository,
    private val gate: CompletableDeferred<Unit>,
) : ProjectsRepository by delegate {
    constructor(gate: CompletableDeferred<Unit>) : this(FakeProjectsRepository(), gate)

    override suspend fun create(item: Project): Result<Project> {
        gate.await()
        return delegate.create(item)
    }
}
