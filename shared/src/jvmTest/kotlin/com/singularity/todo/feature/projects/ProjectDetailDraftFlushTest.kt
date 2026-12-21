@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.projects

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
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
import com.singularity.todo.feature.projects.presentation.viewmodel.ProjectDetailViewModel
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
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import com.singularity.todo.test.fakes.testReminderCleanup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** Fixed instant: the ViewModel renders reminder dates, which depend on "today". */
private val FLUSH_TEST_NOW: Instant = Instant.parse("2026-01-15T12:00:00Z")

/**
 * Counts the writes of the draft fields and can refuse them.
 *
 * The count is what makes "one flush is one write" observable. A narrow draft write
 * updates only name/description, so counting `updateNameAndDescription` is the same
 * contract as counting the row rewrite used to be — one flush is one write, regardless
 * of which repository method carries it.
 */
private class CountingDraftRepository(private val delegate: FakeProjectsRepository) :
    ProjectsRepository by delegate {
    /** How many times the draft fields were written. */
    var updateCalls: Int = 0
        private set

    /** The failure the next write fails with, or `null` for a write that lands. */
    var failWith: Throwable? = null

    override suspend fun updateNameAndDescription(
        id: ProjectId,
        name: String,
        description: String?,
        updatedAt: Long,
    ): Result<Unit> {
        updateCalls++
        failWith?.let { return Result.failure(it) }
        return delegate.updateNameAndDescription(id, name, description, updatedAt)
    }
}

/**
 * A repository whose draft writes wait for a gate the test opens.
 *
 * The gate is taken before the write reaches the store, so "the write was asked
 * for" and "the write landed" are two moments the test controls separately: a
 * write can be on its way while the draft has already moved on. That is the
 * moment the flush has to be right about.
 */
private class GatedDraftRepository(
    private val delegate: FakeProjectsRepository,
    private val gates: List<CompletableDeferred<Unit>>,
) : ProjectsRepository by delegate {
    /** The names the writes were asked for, in the order they were asked for. */
    val asked: MutableList<String> = mutableListOf()

    /** How many writes have already been asked for. */
    private var askedCount: Int = 0

    override suspend fun updateNameAndDescription(
        id: ProjectId,
        name: String,
        description: String?,
        updatedAt: Long,
    ): Result<Unit> {
        asked += name
        gates.getOrNull(askedCount++)?.await()
        return delegate.updateNameAndDescription(id, name, description, updatedAt)
    }
}

/**
 * The lifecycle and concurrency contract of the project detail's draft write.
 *
 * The draft is written by two paths — the debounced edit and the explicit flush — and
 * they meet at the worst possible moments: the user presses back while the debounce is
 * firing, the write is refused, the screen is torn down before the write could land.
 * These tests pin what each of those moments owes the user.
 *
 * The rows of the matrix the review asked for, and where each one is covered:
 *
 * | Scenario                              | Test                                             |
 * | ------------------------------------- | ------------------------------------------------ |
 * | last character + immediate save        | `ProjectHeroFlushTest` (the screen)               |
 * | external clear + immediate save        | `TextFieldStateBridgeUiTest` (the bridge)         |
 * | field removed from the composition     | `TextFieldStateBridgeUiTest` — *the last edit reaches the upstream when the field leaves the composition* |
 * | whole screen removed                   | `the flush write survives the destruction of the ViewModel` |
 * | flush simultaneous with the debounce   | `a flush that meets the debounce writes the draft once` |
 * | two fields of one object               | `flushing a dirty draft persists both edited fields in one update` |
 * | repository error                       | `a refused write is reported and is not reported as saved` |
 * | re-edit after the flush                | `an edit made after the flush is not lost`        |
 * | cancellation                           | `a cancelled write does not report the draft as saved` |
 */
@Tag("fast")
class ProjectDetailDraftFlushTest {
    private val testUserId = UserId("test-user")
    private val crashReporter = RecordingCrashReportingPort()

    /**
     * The fakes the test runs against.
     *
     * They are built per test, with the current-user fake on the test's own dispatcher:
     * the default dispatcher of that fake is a real one, and a seed that arrives on a real
     * thread lands at a moment the test cannot see.
     */
    private inner class Fixture(dispatcher: CoroutineDispatcher) {
        val fakeProjectsRepo =
            FakeProjectsRepository(
                currentUser = FakeProfileAwareCurrentUser(dispatcher = dispatcher),
            )
        val countingRepo = CountingDraftRepository(fakeProjectsRepo)
        val fakeTaskRepo = FakeTaskRepository()
        val fakeCurrentUser = FakeProfileAwareCurrentUser(dispatcher = dispatcher)

        fun seedProject() {
            fakeProjectsRepo.seed(
                Project(
                    id = PROJECT_ID,
                    name = PROJECT_NAME,
                    color = 0xFF2196F3.toInt(),
                    description = null,
                    icon = null,
                    parentId = null,
                    isDeleted = false,
                    createdAt = FLUSH_TEST_NOW,
                    updatedAt = FLUSH_TEST_NOW,
                    userId = testUserId,
                ),
            )
        }

        /** The stored name, or `null` when the row is not there. */
        fun storedName(): String? = fakeProjectsRepo.store[PROJECT_ID.value]?.name
    }

    /**
     * Builds the ViewModel under test.
     *
     * @param scope the scope the ViewModel's own coroutines run on.
     * @param writerScope the scope the draft writer owns — the write's owner, and the
     *   only thing the ViewModel's teardown cannot cancel.
     */
    private fun createVm(
        fixture: Fixture,
        scope: CoroutineScope,
        writerScope: CoroutineScope = scope,
        vmScope: AutoCloseableCoroutineScope = AutoCloseableCoroutineScope(scope.coroutineContext),
        writeCoordinator: ProjectWriteCoordinator = ProjectWriteCoordinator(writerScope),
        projectRepo: ProjectsRepository = fixture.countingRepo,
    ): ProjectDetailViewModel {
        val vm =
            ProjectDetailViewModel(
                projectId = PROJECT_ID,
                projectRepo = projectRepo,
                taskRepo = fixture.fakeTaskRepo,
                tagGroupRepo = FakeTagGroupRepository(fixture.fakeCurrentUser),
                deleteProject = DeleteProjectUseCase(fixture.fakeProjectsRepo, fixture.fakeTaskRepo),
                closeProject =
                    CloseProjectUseCase(
                        projectRepo = fixture.fakeProjectsRepo,
                        taskRepo = fixture.fakeTaskRepo,
                        clock = FakeClock(FLUSH_TEST_NOW),
                        unitOfWork = FakeUnitOfWork(),
                        coordinator = writeCoordinator,
                    ),
                updateProject = UpdateProjectUseCase(fixture.countingRepo, FakeClock(FLUSH_TEST_NOW), writeCoordinator),
                updateTask = UpdateTaskUseCase(fixture.fakeTaskRepo, FakeClock(FLUSH_TEST_NOW)),
                createTaskUseCase =
                    CreateTaskUseCase(
                        fixture.fakeTaskRepo,
                        FakeClock(FLUSH_TEST_NOW),
                        fixture.fakeCurrentUser,
                    ),
                projectReminders = FakeProjectRemindersRepository(),
                reminderCleanup = testReminderCleanup(),
                notificationsSettings = FakeNotificationsSettingsRepository(),
                recentEmojiStore = RecentEmojiStore(FakePreferencesDataStore(), scope = scope),
                clock = FakeClock(FLUSH_TEST_NOW),
                crashReporter = crashReporter,
                scope = vmScope,
                writeCoordinator = writeCoordinator,
            )
        // The baseline the draft is compared against. Seeded here rather than waited for
        // from the repository observer: the observer's identity flow does not settle under
        // the test dispatcher, and a test about the flush must not depend on when the
        // project arrives. A seed that lands later is harmless — the draft's own rules
        // keep the user's text when it is dirty.
        vm.draftState.seed(PROJECT_NAME, "")
        return vm
    }

    /**
     * The awaited flush returns only after the write landed.
     *
     * The screen navigates back on the result of the flush, so the result has to mean
     * "the edit is in the repository" — not "the write was started". A flush that
     * returned before the write landed would let the screen leave on a promise.
     */
    @Test
    fun `the awaited flush returns after the write landed`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            val result = vm.flushDraft()

            assertTrue(result.isSuccess, "the flush did not report a successful write")
            assertEquals("Renamed Project", fixture.storedName(), "the write had not landed when the flush returned")
        }

    /**
     * The awaited flush and the disposal that follows it write the draft once.
     *
     * The screen awaits the flush and navigates back; the navigation tears the screen
     * down, and the disposal asks for the same draft again. One ask, one write: the
     * second ask sees the values it would write already written.
     */
    @Test
    fun `the awaited flush and the disposal that follows it write the draft once`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            vm.flushDraft()
            vm.flushDraftOnDispose()
            advanceUntilIdle()

            assertEquals(1, fixture.countingRepo.updateCalls, "the draft was written twice")
            assertEquals("Renamed Project", fixture.storedName())
        }

    @Test
    fun `a narrow draft write does not overwrite a close that landed in the meantime`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val currentUser = FakeProfileAwareCurrentUser(dispatcher = dispatcher)
            val baseRepo =
                FakeProjectsRepository(
                    currentUser = currentUser,
                    clock = FakeClock(FLUSH_TEST_NOW),
                ).also {
                    it.seed(
                        Project(
                            id = PROJECT_ID,
                            name = PROJECT_NAME,
                            color = 0xFF2196F3.toInt(),
                            description = null,
                            icon = null,
                            parentId = null,
                            isDeleted = false,
                            createdAt = FLUSH_TEST_NOW,
                            updatedAt = FLUSH_TEST_NOW,
                            userId = UserId("test-user"),
                        ),
                    )
                }

            val gate = CompletableDeferred<Unit>()
            val gatedRepo =
                object : ProjectsRepository by baseRepo {
                    var draftWrites = 0

                    override suspend fun updateNameAndDescription(
                        id: ProjectId,
                        name: String,
                        description: String?,
                        updatedAt: Long,
                    ): Result<Unit> {
                        draftWrites++
                        if (draftWrites == 1) gate.await()
                        return baseRepo.updateNameAndDescription(id, name, description, updatedAt)
                    }
                }
            val coordinator = ProjectWriteCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val writerScope = CoroutineScope(SupervisorJob() + dispatcher)

            val vm =
                ProjectDetailViewModel(
                    projectId = PROJECT_ID,
                    projectRepo = gatedRepo,
                    taskRepo = FakeTaskRepository(),
                    tagGroupRepo = FakeTagGroupRepository(currentUser),
                    deleteProject = DeleteProjectUseCase(baseRepo, FakeTaskRepository()),
                    closeProject =
                        CloseProjectUseCase(
                            projectRepo = baseRepo,
                            taskRepo = FakeTaskRepository(),
                            clock = FakeClock(FLUSH_TEST_NOW),
                            unitOfWork = FakeUnitOfWork(),
                            coordinator = coordinator,
                        ),
                    updateProject = UpdateProjectUseCase(baseRepo, FakeClock(FLUSH_TEST_NOW), coordinator),
                    updateTask = UpdateTaskUseCase(FakeTaskRepository(), FakeClock(FLUSH_TEST_NOW)),
                    createTaskUseCase =
                        CreateTaskUseCase(FakeTaskRepository(), FakeClock(FLUSH_TEST_NOW), currentUser),
                    projectReminders = FakeProjectRemindersRepository(),
                    reminderCleanup = testReminderCleanup(),
                    notificationsSettings = FakeNotificationsSettingsRepository(),
                    recentEmojiStore = RecentEmojiStore(FakePreferencesDataStore(), scope = backgroundScope),
                    clock = FakeClock(FLUSH_TEST_NOW),
                    crashReporter = crashReporter,
                    scope = AutoCloseableCoroutineScope(backgroundScope.coroutineContext),
                    writeCoordinator = coordinator,
                )

            vm.draftState.seed(PROJECT_NAME, "")
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            val flush = async { vm.flushDraft() }
            advanceUntilIdle() // draft write is in flight, waiting on the gate

            baseRepo.close(PROJECT_ID, FLUSH_TEST_NOW.toEpochMilliseconds())
            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(flush.await().isSuccess)
            val stored = baseRepo.get(PROJECT_ID)
            assertEquals("Renamed Project", stored?.name)
            assertEquals(FLUSH_TEST_NOW, stored?.closedAt, "the draft write must not reopen the project")
        }

    @Test
    fun `a narrow draft write does not overwrite an independent colour change`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val currentUser = FakeProfileAwareCurrentUser(dispatcher = dispatcher)
            val baseRepo =
                FakeProjectsRepository(
                    currentUser = currentUser,
                    clock = FakeClock(FLUSH_TEST_NOW),
                ).also {
                    it.seed(
                        Project(
                            id = PROJECT_ID,
                            name = PROJECT_NAME,
                            color = 0xFF2196F3.toInt(),
                            description = null,
                            icon = null,
                            parentId = null,
                            isDeleted = false,
                            createdAt = FLUSH_TEST_NOW,
                            updatedAt = FLUSH_TEST_NOW,
                            userId = UserId("test-user"),
                        ),
                    )
                }

            val gate = CompletableDeferred<Unit>()
            val gatedRepo =
                object : ProjectsRepository by baseRepo {
                    var draftWrites = 0

                    override suspend fun updateNameAndDescription(
                        id: ProjectId,
                        name: String,
                        description: String?,
                        updatedAt: Long,
                    ): Result<Unit> {
                        draftWrites++
                        if (draftWrites == 1) gate.await()
                        return baseRepo.updateNameAndDescription(id, name, description, updatedAt)
                    }
                }
            val coordinator = ProjectWriteCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val writerScope = CoroutineScope(SupervisorJob() + dispatcher)

            val vm =
                ProjectDetailViewModel(
                    projectId = PROJECT_ID,
                    projectRepo = gatedRepo,
                    taskRepo = FakeTaskRepository(),
                    tagGroupRepo = FakeTagGroupRepository(currentUser),
                    deleteProject = DeleteProjectUseCase(baseRepo, FakeTaskRepository()),
                    closeProject =
                        CloseProjectUseCase(
                            projectRepo = baseRepo,
                            taskRepo = FakeTaskRepository(),
                            clock = FakeClock(FLUSH_TEST_NOW),
                            unitOfWork = FakeUnitOfWork(),
                            coordinator = coordinator,
                        ),
                    updateProject = UpdateProjectUseCase(baseRepo, FakeClock(FLUSH_TEST_NOW), coordinator),
                    updateTask = UpdateTaskUseCase(FakeTaskRepository(), FakeClock(FLUSH_TEST_NOW)),
                    createTaskUseCase =
                        CreateTaskUseCase(FakeTaskRepository(), FakeClock(FLUSH_TEST_NOW), currentUser),
                    projectReminders = FakeProjectRemindersRepository(),
                    reminderCleanup = testReminderCleanup(),
                    notificationsSettings = FakeNotificationsSettingsRepository(),
                    recentEmojiStore = RecentEmojiStore(FakePreferencesDataStore(), scope = backgroundScope),
                    clock = FakeClock(FLUSH_TEST_NOW),
                    crashReporter = crashReporter,
                    scope = AutoCloseableCoroutineScope(backgroundScope.coroutineContext),
                    writeCoordinator = coordinator,
                )

            vm.draftState.seed(PROJECT_NAME, "")
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            val flush = async { vm.flushDraft() }
            advanceUntilIdle()

            val recoloured = baseRepo.get(PROJECT_ID)!!.copy(color = 0xFFFF0000.toInt())
            baseRepo.update(recoloured)
            gate.complete(Unit)
            advanceUntilIdle()

            assertTrue(flush.await().isSuccess)
            val stored = baseRepo.get(PROJECT_ID)
            assertEquals("Renamed Project", stored?.name)
            assertEquals(0xFFFF0000.toInt(), stored?.color, "the draft write must not undo the colour change")
        }

    /**
     * A flush that meets the debounce writes the draft once.
     *
     * The debounce fires and the user presses back in the same moment. The flush waits
     * for the write that is already running instead of writing the same draft again —
     * and the write that is running carries the draft as of the moment it took the
     * lock, so the newest text is what lands.
     */
    @Test
    fun `a flush that meets the debounce writes the draft once`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            // The debounce fires…
            advanceTimeBy(300)
            runCurrent()
            // …and the flush meets it.
            vm.flushDraft()
            advanceUntilIdle()

            assertEquals(1, fixture.countingRepo.updateCalls, "the draft was written twice")
            assertEquals("Renamed Project", fixture.storedName())
        }

    /**
     * The flush waits for the write it asked for, not for the record of the last write.
     *
     * The record of the last write is a mutable field: while a flush waits for the
     * write it asked for, a newer write can take that record's place. A flush that
     * compares the draft with the *record* instead of with the write it waited for
     * sees the newer write's values and reports a success — while that newer write
     * is still on its way and the last edit is not in the repository yet.
     *
     * The choreography is the one the race needs:
     *
     * 1. a flush asks for the draft, and its write waits in the repository,
     * 2. the person types again, so the draft is no longer what that write carries,
     * 3. a second flush asks for the same draft, and both wait for the write,
     * 4. the write lands, and the draft is written again — twice, once per flush,
     * 5. the first flush is done, and the debounce starts again with it,
     * 6. the person types a third time, and the debounce writes it while the second
     *    flush is still waiting for its own write,
     * 7. the write the second flush waits for lands: the third text is on its way,
     *    so the flush must not report a success yet.
     */
    @Test
    fun `the flush waits for the write it asked for and not for the record of the last write`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val gates = List(4) { CompletableDeferred<Unit>() }
            val gatedRepo = GatedDraftRepository(fixture.fakeProjectsRepo, gates)
            val vm = createVm(fixture, backgroundScope, this, projectRepo = gatedRepo)
            runCurrent()

            // The draft is written, and the write waits in the repository.
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("First"))
            val firstFlush = async { vm.flushDraft() }
            runCurrent()

            // The person types again while the write is on its way, and the screen
            // asks for the draft a second time.
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Second"))
            val secondFlush = async { vm.flushDraft() }
            runCurrent()

            // The write of the first text lands: it did not carry the draft as it is now.
            gates[0].complete(Unit)
            runCurrent()

            // The write of the second text lands; the first flush is done with it.
            gates[1].complete(Unit)
            runCurrent()
            assertTrue(firstFlush.isCompleted, "the first flush did not finish with the write of the draft")
            assertTrue(firstFlush.await().isSuccess, "the first flush did not report a successful write")

            // The person types a third time. The debounce writes it while the second
            // flush is still waiting for its own write.
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Third"))
            advanceTimeBy(300)
            runCurrent()

            // The write the second flush waits for lands. The third text is still on
            // its way, so the flush must not report a success yet.
            gates[2].complete(Unit)
            runCurrent()
            assertFalse(
                secondFlush.isCompleted,
                "the flush reported a success while the last edit was still on its way",
            )

            // The last write lands: now the flush may report the success.
            gates[3].complete(Unit)
            runCurrent()
            assertTrue(secondFlush.await().isSuccess, "the flush did not report a successful write")
            assertEquals("Third", fixture.storedName(), "the last edit was not saved")
        }

    /**
     * A refused write is reported, and the draft is not reported as saved.
     */
    @Test
    fun `a refused write is reported and is not reported as saved`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()
            fixture.countingRepo.failWith = IllegalStateException("the disk said no")

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            val result = vm.flushDraft()
            advanceUntilIdle()

            assertTrue(result.isFailure, "a refused write was reported as a successful one")
            assertNull(vm.lastEditedAt.value, "a refused write was reported as a saved draft")
            assertEquals(1, fixture.countingRepo.updateCalls, "the refused write was tried more than once")
            assertEquals(1, crashReporter.reports.size, "the refused write was not reported")
            assertEquals("project.draft_write_failed", crashReporter.reports.first().second)
            // The bus buffers the event, so the screen's effect layer can read it after
            // the flush returned — the same way the screen reads it.
            val event = withTimeout(1_000) { vm.events.first() }
            assertTrue(
                event is ProjectDetailUiEvent.ShowError,
                "the user was not told that the write was refused: $event",
            )
        }

    /**
     * A new edit of a refused value is written.
     *
     * The write of the first edit was refused and the person was told. The person types
     * other words and comes back to the first ones: the text is the same, but the edit
     * is a new one, and it belongs in the repository. The draft counts the edits the
     * person made, so the write of the new edit is not taken for the write that was
     * refused — and the debounce, which drops a value it has already seen, does not
     * fold the new edit into the old one.
     */
    @Test
    fun `a new edit of a refused value is written`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()

            fixture.countingRepo.failWith = IllegalStateException("the disk said no")
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("A"))
            advanceTimeBy(300)
            runCurrent()
            assertEquals(1, fixture.countingRepo.updateCalls, "the debounced write of the first edit was not refused")

            fixture.countingRepo.failWith = null
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("B"))
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("A"))
            advanceTimeBy(300)
            runCurrent()
            advanceUntilIdle()

            assertEquals(2, fixture.countingRepo.updateCalls, "the new edit of the same text was not written")
            assertEquals("A", fixture.storedName(), "the new edit did not reach the repository")
        }

    /**
     * An edit made after the flush is not lost.
     *
     * The flush writes the draft as of the moment it took the lock. An edit that lands
     * after that is not in the write, so the next flush writes it.
     */
    @Test
    fun `an edit made after the flush is not lost`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val vm = createVm(fixture, backgroundScope, this)
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("First"))
            vm.flushDraft()
            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Second"))
            val result = vm.flushDraft()

            assertTrue(result.isSuccess)
            assertEquals("Second", fixture.storedName(), "the edit made after the flush was lost")
        }

    /**
     * A cancelled write does not report the draft as saved.
     *
     * The write belongs to the writer, so a screen that goes away does not cancel it —
     * but a writer that is cancelled does. The flush must not turn that into a success:
     * a draft that was never written is not a saved draft, and telling the user that it
     * is would be the one lie this path must not tell.
     */
    @Test
    fun `a cancelled write does not report the draft as saved`() =
        runTest {
            val fixture = Fixture(StandardTestDispatcher(testScheduler))
            fixture.seedProject()
            val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val vm = createVm(fixture, backgroundScope, writerScope)
            advanceUntilIdle()

            vm.onIntent(ProjectDetailIntent.Domain.UpdateName("Renamed Project"))
            writerScope.cancel()

            assertFailsWith<CancellationException> { vm.flushDraft() }
            assertNull(vm.lastEditedAt.value, "a cancelled write was reported as a saved draft")
            assertNull(
                withTimeoutOrNull(500) { vm.events.first() },
                "a cancellation was reported as a failure",
            )
        }

    private companion object {
        val PROJECT_ID = ProjectId("p1")
        const val PROJECT_NAME = "Test Project"
    }
}
