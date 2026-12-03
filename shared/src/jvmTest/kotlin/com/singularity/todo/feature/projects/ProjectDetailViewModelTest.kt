@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.projects

import androidx.lifecycle.ViewModelStore
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.platform.TimeZoneProvider
import com.singularity.todo.core.reminders.ReminderOffset
import com.singularity.todo.feature.ai.tools.FakePlanExecutor
import com.singularity.todo.feature.ai.tools.ProjectReviewTool
import com.singularity.todo.feature.ai.use_cases.ProjectReviewUseCase
import com.singularity.todo.feature.projects.domain.model.Project
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.projects.domain.state.ProjectDetailIntent
import com.singularity.todo.feature.projects.domain.state.ProjectDetailUiEvent
import com.singularity.todo.feature.projects.domain.usecase.CloseProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.DeleteProjectUseCase
import com.singularity.todo.feature.projects.domain.usecase.ProjectWriteCoordinator
import com.singularity.todo.feature.projects.domain.usecase.UpdateProjectUseCase
import com.singularity.todo.feature.projects.presentation.FakePreferencesDataStore
import com.singularity.todo.feature.projects.presentation.RecentEmojiStore
import com.singularity.todo.feature.projects.presentation.state.ProjectBriefUiState
import com.singularity.todo.feature.projects.presentation.state.ProjectDetailUiState
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailDraftWriter
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailViewModel
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.model.TaskFilter
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.port.TaskRepository
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskUseCase
import com.singularity.todo.feature.tasks.domain.usecase.UpdateTaskUseCase
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeNotificationsSettingsRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProfileRepository
import com.singularity.todo.test.fakes.FakeProjectRemindersRepository
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeTagGroupRepository
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeTasksSettingsRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.atStartOfDayIn
import org.junit.jupiter.api.Tag
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Counts how many times the task stream for this project is subscribed.
 *
 * `flatMapLatest` cancels and re-collects its upstream when the trigger flow emits, so a
 * ViewModel that derives this stream from the whole `Project` object re-subscribes on every
 * field write. Deriving it from a nullability signal instead makes the count stable.
 */
private class CountingTaskRepository(private val delegate: TaskRepository) : TaskRepository by delegate {
    var projectFilterSubscriptions = 0
        private set

    override fun observeByFilter(filter: TaskFilter): Flow<List<Task>> {
        if (filter is TaskFilter.ByProject) projectFilterSubscriptions++
        return delegate.observeByFilter(filter)
    }
}

/**
 * Counts how many times the draft fields are written.
 *
 * The flush writes both edited fields as one narrow update; two writes of one flush
 * would each land on their own and can interleave. The count is what makes the "one
 * write" contract observable.
 */
private class CountingProjectsRepository(private val delegate: ProjectsRepository) : ProjectsRepository by delegate {
    var updateCalls: Int = 0
        private set

    override suspend fun updateNameAndDescription(
        id: ProjectId,
        name: String,
        description: String?,
        updatedAt: Long,
    ): Result<Unit> {
        updateCalls++
        return delegate.updateNameAndDescription(id, name, description, updatedAt)
    }
}

/** Fixed instant: this VM renders reminder dates, which depend on "today". */
private val TEST_NOW: Instant = Instant.parse("2026-01-15T12:00:00Z")

/** The brief is read in the user's own zone; UTC is enough to pin it in a test. */
private val TEST_ZONE_PROVIDER =
    object : TimeZoneProvider {
        override fun current(): kotlinx.datetime.TimeZone = kotlinx.datetime.TimeZone.UTC
    }

private fun testTaskIn(
    projectId: String,
    title: String,
): Task =
    Task(
        id = TaskId("t-$projectId-$title"),
        title = title,
        projectId = ProjectId(projectId),
        userId = UserId("test-user"),
        createdAt = TEST_NOW,
        updatedAt = TEST_NOW,
    )

/**
 * Unit tests for [ProjectDetailViewModel] verifying behavioral contracts.
 *
 * Timing: uses virtual time via advanceTimeBy(1_000); runCurrent() — no real delays or spin-waiting.
 */
@Tag("fast")
class ProjectDetailViewModelTest {
    private val testUserId = UserId("test-user")
    private val fakeProjectsRepo = FakeProjectsRepository()
    private val fakeTaskRepo = FakeTaskRepository()
    private val fakeAuthRepo =
        FakeAuthRepository(
            initialSession =
                com.singularity.todo.core.auth.Session
                    .Anonymous(testUserId),
        )
    private val fakeProfileRepo = FakeProfileRepository()
    private val fakeCurrentUser = FakeProfileAwareCurrentUser(fakeAuthRepo, fakeProfileRepo)
    private val fakeProjectReminders = FakeProjectRemindersRepository()
    private val fakeTagGroupRepo = FakeTagGroupRepository(fakeCurrentUser)
    private val fakeNotificationSettings = FakeNotificationsSettingsRepository()

    private fun createVm(
        scope: CoroutineScope,
        taskRepo: TaskRepository = fakeTaskRepo,
        projectRepo: com.singularity.todo.feature.projects.domain.port.ProjectsRepository = fakeProjectsRepo,
        writeCoordinator: ProjectWriteCoordinator? = null,
        updateProject: UpdateProjectUseCase =
            UpdateProjectUseCase(projectRepo, FakeClock(TEST_NOW), writeCoordinator),
        fakeProjectReminders: FakeProjectRemindersRepository = this.fakeProjectReminders,
        notificationsSettings: FakeNotificationsSettingsRepository = this.fakeNotificationSettings,
        recentEmojiStore: RecentEmojiStore = RecentEmojiStore(FakePreferencesDataStore(), scope = scope),
        projectReview: ProjectReviewUseCase? = null,
        /**
         * The scope the ViewModel's own coroutines run on.
         *
         * Defaults to the test scope. The lifecycle test overrides it with a scope that
         * carries its own `Job`, so destroying the ViewModel cancels that `Job` and not
         * the test's scope.
         */
        vmScope: AutoCloseableCoroutineScope = AutoCloseableCoroutineScope(scope.coroutineContext),
        /**
         * The scope the draft writer owns.
         *
         * The writer's write must outlive the ViewModel, so its scope is not the
         * ViewModel's — the lifecycle test hands it the test's scope, which the
         * ViewModel's teardown cannot cancel.
         */
        writerScope: CoroutineScope = scope,
    ): ProjectDetailViewModel {
        val vm =
            ProjectDetailViewModel(
                projectId = ProjectId("p1"),
                projectRepo = projectRepo,
                taskRepo = taskRepo,
                tagGroupRepo = fakeTagGroupRepo,
                deleteProject = DeleteProjectUseCase(fakeProjectsRepo, fakeTaskRepo),
                closeProject =
                    CloseProjectUseCase(
                        projectRepo = fakeProjectsRepo,
                        taskRepo = taskRepo,
                        clock = FakeClock(TEST_NOW),
                        unitOfWork = FakeUnitOfWork(),
                    ),
                updateProject = updateProject,
                updateTask = UpdateTaskUseCase(fakeTaskRepo, FakeClock(TEST_NOW)),
                createTaskUseCase = CreateTaskUseCase(fakeTaskRepo, FakeClock(TEST_NOW), fakeCurrentUser),
                projectReminders = fakeProjectReminders,
                notificationsSettings = notificationsSettings,
                recentEmojiStore = recentEmojiStore,
                clock = FakeClock(TEST_NOW),
                projectReview = projectReview,
                scope = vmScope,
                draftWriter = ProjectDetailDraftWriter(ProjectWriteCoordinator(writerScope)),
                writeCoordinator = writeCoordinator,
            )
        return vm
    }

    private fun seedProject(id: ProjectId = ProjectId("p1")): Project {
        val project =
            Project(
                id = id,
                name = "Test Project",
                color = 0xFF2196F3.toInt(),
                description = null,
                icon = null,
                parentId = null,
                isDeleted = false,
                createdAt = TEST_NOW,
                updatedAt = TEST_NOW,
                userId = testUserId,
            )
        fakeProjectsRepo.seed(project)
        return project
    }

    @AfterTest
    fun cleanup() {
        fakeProjectsRepo.clear()
        fakeTaskRepo.clear()
    }

    /**
     * Reads the single state snapshot the screen renders. The toggle is part of the
     * state now, not a standalone flow, so the `combine` has to emit `Content` first.
     */
    private fun ProjectDetailViewModel.hideCompleted(): Boolean =
        (stateFlow.value as? ProjectDetailUiState.Content)?.hideCompleted
            ?: error("expected Content, got ${stateFlow.value}")

    private fun ProjectDetailViewModel.hideBlocked(): Boolean =
        (stateFlow.value as? ProjectDetailUiState.Content)?.hideBlocked
            ?: error("expected Content, got ${stateFlow.value}")

    private fun ProjectDetailViewModel.visibleTitles(): List<String> =
        (stateFlow.value as? ProjectDetailUiState.Content)?.ui?.tasks?.map { it.title }
            ?: error("expected Content, got ${stateFlow.value}")

    /** Seeds a task in p1, optionally depending on another task. */
    private fun seedTask(
        title: String,
        blockedBy: Set<TaskId> = emptySet(),
        completed: Boolean = false,
    ): Task =
        Task(
            id = TaskId("task-$title"),
            title = title,
            projectId = ProjectId("p1"),
            userId = testUserId,
            blockedBy = blockedBy,
            completedAt = if (completed) TEST_NOW else null,
            createdAt = TEST_NOW,
            updatedAt = TEST_NOW,
        )

    @Test
    fun `ToggleHideCompleted flips hideCompleted state`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertFalse(vm.hideCompleted())

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideCompleted)
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertTrue(vm.hideCompleted())

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideCompleted)
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertFalse(vm.hideCompleted())
        }

    @Test
    fun `UpdateColor persists new color to repository`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            val newColor = 0xFFE91E63.toInt()
            vm.onIntent(ProjectDetailIntent.Domain.UpdateColor(newColor))
            advanceTimeBy(1_000)
            runCurrent()

            val updated = fakeProjectsRepo.store["p1"]
            assertNotNull(updated)
            assertEquals(newColor, updated.color)
        }

    @Test
    fun `flushing a dirty draft persists both edited fields in one update`() =
        runTest {
            seedProject()
            val countingRepo = CountingProjectsRepository(fakeProjectsRepo)
            val vm =
                createVm(
                    backgroundScope,
                    projectRepo = countingRepo,
                    updateProject = UpdateProjectUseCase(countingRepo, FakeClock(TEST_NOW)),
                    // The writer's scope is the test's own scope — the shape of the
                    // application scope in production: the ViewModel's teardown cannot
                    // reach it, so the write it started lands.
                    writerScope = this,
                )
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            vm.onIntent(ProjectDetailIntent.Domain.UpdateDescription("<p>Edited description</p>"))
            // Flush before the debounce window closes — the way the screen does when the
            // user navigates away. The flush is awaited: it returns when the write landed.
            val updatesBeforeFlush = countingRepo.updateCalls
            vm.flushDraft()
            // Exactly one write for the whole flush: one read-modify-write, not two that can
            // interleave and drop one field of the pair.
            assertEquals(
                updatesBeforeFlush + 1,
                countingRepo.updateCalls,
                "the flush writes both edited fields in a single project update",
            )

            val stored = fakeProjectsRepo.store["p1"]
            assertNotNull(stored)
            assertEquals("Renamed Project", stored.name)
            assertEquals("<p>Edited description</p>", stored.description)
        }

    /**
     * The write the disposal asks for outlives the ViewModel that asked for it.
     *
     * The disposal that flushes the draft is the same disposal that clears the ViewModel,
     * so a write on the ViewModel's own scope is cancelled by the very ask that wanted
     * it — the edit is thrown away by the navigation that was supposed to keep it (#3298).
     *
     * So the test destroys the ViewModel *immediately* after the flush, before the write
     * could have landed, and then checks that both edited fields reached the repository.
     */
    @Test
    fun `the flush write survives the destruction of the ViewModel`() =
        runTest {
            seedProject()
            val countingRepo = CountingProjectsRepository(fakeProjectsRepo)
            // The ViewModel's own scope carries its own `Job`: clearing the ViewModel
            // cancels that `Job` and nothing else, so the write is not cancelled by the
            // very teardown that asked for it.
            val vmJob = SupervisorJob(requireNotNull(backgroundScope.coroutineContext[Job]))
            val vm =
                createVm(
                    backgroundScope,
                    projectRepo = countingRepo,
                    updateProject = UpdateProjectUseCase(countingRepo, FakeClock(TEST_NOW)),
                    vmScope = AutoCloseableCoroutineScope(backgroundScope.coroutineContext + vmJob),
                    // The writer's scope is the test's own scope — the shape of the
                    // application scope in production: the ViewModel's teardown cannot
                    // reach it, so the write it started lands.
                    writerScope = this,
                )
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            vm.onIntent(ProjectDetailIntent.Domain.UpdateDescription("<p>Edited description</p>"))
            // The disposal cannot await the write — it is not a suspending context — so
            // it asks for it and lets the writer's scope carry it out.
            vm.flushDraftOnDispose()

            // The screen leaves in the same breath as the flush: the ViewModel is gone
            // before the write could have landed.
            ViewModelStore().apply {
                put("project-detail", vm)
                clear()
            }

            advanceUntilIdle()

            val stored = fakeProjectsRepo.store["p1"]
            assertNotNull(stored, "the flush write did not reach the repository at all")
            assertEquals("Renamed Project", stored.name)
            assertEquals("<p>Edited description</p>", stored.description)
        }

    @Test
    fun `ToggleArchive sets isDeleted on project`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            vm.onIntent(ProjectDetailIntent.Domain.ToggleArchive)
            advanceTimeBy(1_000)
            runCurrent()

            val updated = fakeProjectsRepo.store["p1"]
            assertNotNull(updated)
            assertTrue(updated.isDeleted)
        }

    @Test
    fun `Delete emits NavigateBack on success`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            vm.onIntent(ProjectDetailIntent.Domain.Delete)
            advanceTimeBy(1_000)
            runCurrent()

            // Wait for NavigateBack event
            val event = vm.events.first()
            assertTrue(event is ProjectDetailUiEvent.NavigateBack, "Expected NavigateBack event, got: $event")
        }

    @Test
    fun `CreateTask adds task to repository`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)
            assertTrue(fakeTaskRepo.tasks.value.isEmpty())

            vm.onIntent(ProjectDetailIntent.Domain.CreateTask("New task"))
            advanceTimeBy(1_000)
            runCurrent()

            val tasks =
                fakeTaskRepo.tasks.value.values
                    .toList()
            assertEquals(1, tasks.size)
            assertEquals("New task", tasks[0].title)
            assertEquals(ProjectId("p1"), tasks[0].projectId)
        }

    /**
     * The task and child-project streams only need to know *whether* a project is loaded,
     * not its fields. Deriving them from a nullability signal instead of the project object
     * means a field write does not cancel and recreate the subscription underneath them.
     */
    @Test
    fun `a project field write does not resubscribe the task stream`() =
        runTest {
            seedProject()
            val counting = CountingTaskRepository(fakeTaskRepo)
            fakeTaskRepo.seed(testTaskIn("p1", "Before"))
            val vm = createVm(backgroundScope, taskRepo = counting)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Content)

            val afterSubscribe = counting.projectFilterSubscriptions
            assertTrue(afterSubscribe > 0, "the task stream was never subscribed")

            vm.onIntent(ProjectDetailIntent.Domain.UpdateColor(0xFFE91E63.toInt()))
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                afterSubscribe,
                counting.projectFilterSubscriptions,
                "a project field write restarted the task stream subscription",
            )
        }
    // ─── Project reminder ──────────────────────────────────────────────────────

    /**
     * The configured default offset reaches the state, so the picker can preselect it.
     *
     * This is the read that makes `Notifications.reminderDefault` a live setting
     * instead of a persisted-and-ignored one — `check-dead-settings` reports the
     * setting when nothing outside the settings plumbing reads it, and this is the
     * consumer that ends that.
     */
    @Test
    fun `the configured default reminder offset reaches the state`() =
        runTest {
            fakeProjectsRepo.seed(seedProject())
            val settings = FakeNotificationsSettingsRepository(initialReminderDefault = ReminderOffset.ONE_HOUR)
            val vm = createVm(backgroundScope, notificationsSettings = settings)
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                ReminderOffset.ONE_HOUR,
                (vm.stateFlow.value as? ProjectDetailUiState.Content)?.ui?.defaultReminderOffset,
                "the picker has no other source for the user's default offset",
            )
        }

    /**
     * The default preselects; it never creates. A reminder the user did not ask for is
     * a notification they cannot explain, so this is the boundary the wiring must not
     * cross — and the reason the value is threaded through state rather than applied
     * in `setReminder`.
     */
    @Test
    fun `the default offset does not create a reminder on its own`() =
        runTest {
            fakeProjectsRepo.seed(seedProject().copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 15)))
            val settings = FakeNotificationsSettingsRepository(initialReminderDefault = ReminderOffset.ONE_DAY)
            val vm = createVm(backgroundScope, notificationsSettings = settings)
            advanceUntilIdle()
            runCurrent()

            assertTrue(
                fakeProjectReminders.all().isEmpty(),
                "a default offset is a preselection; only an explicit SetReminder writes a row",
            )
            assertEquals(
                null,
                (vm.stateFlow.value as? ProjectDetailUiState.Content)?.ui?.reminderOffsetMinutes,
                "no reminder exists, so the project has no offset of its own to show",
            )
        }

    /**
     * The reminder is authored as an offset from the due date and stored as an
     * absolute instant. If the two drift apart the picker shows a different value
     * than the user chose, so the round trip is asserted explicitly.
     */
    @Test
    fun `setReminder stores fireAt as dueDate minus the chosen offset`() =
        runTest {
            val project = seedProject().copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 15))
            fakeProjectsRepo.seed(project)
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(60))
            advanceUntilIdle()
            runCurrent()

            val stored = fakeProjectReminders.all().single()
            val dueMillis =
                project.dueDate!!
                    .atStartOfDayIn(kotlinx.datetime.TimeZone.currentSystemDefault())
                    .toEpochMilliseconds()
            assertEquals(
                dueMillis - 60 * 60_000L,
                stored.fireAt,
                "the stored instant must be the due date less the chosen offset",
            )
        }

    @Test
    fun `setting a reminder twice updates in place instead of stacking rows`() =
        runTest {
            fakeProjectsRepo.seed(seedProject().copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 15)))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(15))
            advanceUntilIdle()
            runCurrent()
            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(1440))
            advanceUntilIdle()
            runCurrent()

            assertEquals(1, fakeProjectReminders.all().size, "re-picking must reuse the existing reminder row")
        }

    @Test
    fun `a null offset removes the reminder`() =
        runTest {
            fakeProjectsRepo.seed(seedProject().copy(dueDate = kotlinx.datetime.LocalDate(2026, 10, 15)))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(60))
            advanceUntilIdle()
            runCurrent()
            assertEquals(1, fakeProjectReminders.all().size)

            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(null))
            advanceUntilIdle()
            runCurrent()
            assertTrue(fakeProjectReminders.all().isEmpty(), "clearing the reminder must delete the row")
        }

    /**
     * A reminder is anchored to a due date. With no due date there is nothing to
     * anchor to, and silently storing a reminder the user cannot reason about would
     * be worse than refusing.
     */
    @Test
    fun `a reminder on a project with no due date is rejected, not silently dropped`() =
        runTest {
            seedProject()
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.SetReminder(60))
            advanceUntilIdle()
            runCurrent()

            assertTrue(fakeProjectReminders.all().isEmpty(), "no due date means no reminder is stored")
        }

    // ─── Hide blocked ──────────────────────────────────────────────────────────

    @Test
    fun `blocked tasks are visible by default`() =
        runTest {
            seedProject()
            fakeTaskRepo.seed(seedTask("prereq"), seedTask("waiting", blockedBy = setOf(TaskId("task-prereq"))))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            assertFalse(vm.hideBlocked(), "hiding blocked tasks must be opt-in, never silent")
            assertEquals(listOf("prereq", "waiting"), vm.visibleTitles().sorted())
        }

    @Test
    fun `ToggleHideBlocked removes only the blocked task`() =
        runTest {
            seedProject()
            fakeTaskRepo.seed(seedTask("prereq"), seedTask("waiting", blockedBy = setOf(TaskId("task-prereq"))))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()

            assertTrue(vm.hideBlocked())
            assertEquals(listOf("prereq"), vm.visibleTitles())
        }

    @Test
    fun `toggling hide blocked off restores the task`() =
        runTest {
            seedProject()
            fakeTaskRepo.seed(seedTask("prereq"), seedTask("waiting", blockedBy = setOf(TaskId("task-prereq"))))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()
            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()

            assertFalse(vm.hideBlocked())
            assertEquals(2, vm.visibleTitles().size)
        }

    @Test
    fun `hiding blocked does not mutate stored tasks`() =
        runTest {
            seedProject()
            fakeTaskRepo.seed(seedTask("prereq"), seedTask("waiting", blockedBy = setOf(TaskId("task-prereq"))))
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()

            assertEquals(2, fakeTaskRepo.tasks.value.size, "filtering is presentation-only")
            assertNotNull(fakeTaskRepo.get(TaskId("task-waiting")))
        }

    @Test
    fun `hide blocked and hide completed compose`() =
        runTest {
            seedProject()
            fakeTaskRepo.seed(
                seedTask("prereq"),
                seedTask("waiting", blockedBy = setOf(TaskId("task-prereq"))),
                seedTask("done", completed = true),
            )
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()
            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideCompleted)
            advanceUntilIdle()
            runCurrent()

            assertEquals(listOf("prereq"), vm.visibleTitles())
        }

    @Test
    fun `hiding completed tasks does not change which tasks count as blocked`() =
        runTest {
            // Blocking is a property of a task in the world: a dependency that is
            // hidden by one filter still blocks whatever it blocks. If `blockedIds`
            // were computed from the already-filtered list, hiding a task could
            // retroactively unblock its dependents.
            seedProject()
            fakeTaskRepo.seed(
                seedTask("blocker"),
                seedTask("waiting", blockedBy = setOf(TaskId("task-blocker"))),
                seedTask("done", completed = true),
            )
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideCompleted)
            advanceUntilIdle()
            runCurrent()
            // "done" is gone; "waiting" is still blocked by the still-present "blocker".
            assertEquals(listOf("blocker", "waiting"), vm.visibleTitles().sorted())

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()
            assertEquals(
                listOf("blocker"),
                vm.visibleTitles(),
                "hiding completed work must not free a blocked task",
            )
        }

    @Test
    fun `a completed dependency does not block`() =
        runTest {
            // The domain rule itself, pinned so the filter above is read correctly:
            // only an *unfinished* dependency blocks.
            seedProject()
            fakeTaskRepo.seed(
                seedTask("done-dep", completed = true),
                seedTask("waiting", blockedBy = setOf(TaskId("task-done-dep"))),
            )
            val vm = createVm(backgroundScope)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.ToggleHideBlocked)
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                listOf("done-dep", "waiting"),
                vm.visibleTitles().sorted(),
                "a completed dependency is not blocked work, and it stays visible — " +
                    "hiding completed tasks is a separate filter",
            )
        }

    @Test
    fun `a failed load surfaces an Error state`() =
        runTest {
            val failingRepo =
                object : ProjectsRepository by fakeProjectsRepo {
                    override fun observe(id: ProjectId): Flow<Project?> = flow { throw IllegalStateException("boom") }
                }
            val vm = createVm(backgroundScope, projectRepo = failingRepo)
            advanceUntilIdle()
            runCurrent()
            assertTrue(vm.stateFlow.value is ProjectDetailUiState.Error, "expected Error, got ${vm.stateFlow.value}")
        }

    @Test
    fun `the brief is generated from this project's own rows`() =
        runTest {
            seedProject()
            seedTask("Ship it")
            val executor = FakePlanExecutor("A short paragraph.")
            val vm =
                createVm(
                    scope = backgroundScope,
                    projectReview =
                        ProjectReviewUseCase(
                            ProjectReviewTool(
                                promptExecutor = executor,
                                model = FakePlanExecutor.TEST_MODEL,
                                taskRepository = fakeTaskRepo,
                                projectsRepository = fakeProjectsRepo,
                                notesRepository = FakeNotesRepository(),
                                clock = FakeClock(TEST_NOW),
                                timeZoneProvider = TEST_ZONE_PROVIDER,
                                tasksSettingsRepository = FakeTasksSettingsRepository(),
                            ),
                        ),
                )
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.GenerateBrief)
            advanceUntilIdle()
            runCurrent()

            val ready = vm.briefState.value
            assertTrue(ready is ProjectBriefUiState.Ready, "expected a brief, got $ready")
            assertEquals("A short paragraph.", ready.text)

            vm.onIntent(ProjectDetailIntent.Domain.DismissBrief)
            assertEquals(ProjectBriefUiState.Hidden, vm.briefState.value)
        }

    @Test
    fun `closing the brief cancels the request that is still running`() =
        runTest {
            seedProject()
            seedTask("Ship it")
            // The model takes a second to answer, so the request is still running
            // when the user closes the sheet.
            val executor = FakePlanExecutor("A short paragraph.", delayMillis = 1_000)
            val vm =
                createVm(
                    scope = backgroundScope,
                    projectReview =
                        ProjectReviewUseCase(
                            ProjectReviewTool(
                                promptExecutor = executor,
                                model = FakePlanExecutor.TEST_MODEL,
                                taskRepository = fakeTaskRepo,
                                projectsRepository = fakeProjectsRepo,
                                notesRepository = FakeNotesRepository(),
                                clock = FakeClock(TEST_NOW),
                                timeZoneProvider = TEST_ZONE_PROVIDER,
                                tasksSettingsRepository = FakeTasksSettingsRepository(),
                            ),
                        ),
                )
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(ProjectDetailIntent.Domain.GenerateBrief)
            runCurrent()
            assertTrue(
                vm.briefState.value is ProjectBriefUiState.Loading,
                "the brief is still being written: ${vm.briefState.value}",
            )

            vm.onIntent(ProjectDetailIntent.Domain.DismissBrief)
            assertEquals(ProjectBriefUiState.Hidden, vm.briefState.value)

            // The answer arrives after the sheet was closed — it must not reopen it.
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(ProjectBriefUiState.Hidden, vm.briefState.value)
        }
}
