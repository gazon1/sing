@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.model.ProjectId
import com.singularity.todo.feature.tags.TagId
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.TaskPriority
import com.singularity.todo.feature.tasks.domain.state.TaskCreateDiscardState
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskCreateUiEvent
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.domain.usecase.CreateTaskFromDraftUseCase
import com.singularity.todo.feature.tasks.domain.usecase.MaterializeRecurringSeriesUseCase
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateDeps
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import com.singularity.todo.feature.tasks.presentation.viewmodel.taskDraftStorageKey
import com.singularity.todo.test.fakes.FakeAttachmentRepository
import com.singularity.todo.test.fakes.FakeAuthRepository
import com.singularity.todo.test.fakes.FakeChecklistRepository
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeTaskRepository
import com.singularity.todo.test.fakes.FakeUnitOfWork
import com.singularity.todo.test.fakes.TEST_TZ
import com.singularity.todo.test.helpers.VmScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import com.singularity.todo.test.helpers.testVm as harnessTestVm

/**
 * The guard that closes the create editor to every edit after the discard.
 *
 * The discard says that the draft is thrown away. An edit that arrives after it
 * would put the thrown-away text back into the store through the autosave, and
 * the next editor would open it — the resurrection the discard exists to prevent
 * (#3380). The guard is at the door of the editor, so every intent is covered by
 * it; these rows are the intents a per-branch guard would have missed.
 */
@Tag("fast")
class TaskCreateDiscardGuardTest {
    private val taskNow: Instant = Instant.parse("2026-09-16T09:00:00Z")

    private val testUserId = UserId("test-user")
    private val fakeTaskRepo = FakeTaskRepository()
    private val fakeCurrentUser =
        FakeProfileAwareCurrentUser(
            FakeAuthRepository(
                initialSession = Session.Anonymous(testUserId),
            ),
        )
    private val fakeChecklistRepository = FakeChecklistRepository()
    private val fakeAttachmentRepository = FakeAttachmentRepository(currentUser = fakeCurrentUser)

    private fun TestScope.createVm(
        initialProjectId: ProjectId? = null,
        draftStore: DraftStore = FakeDraftStore(),
    ): TaskCreateViewModel =
        harnessTestVm(
            stateAccessor = { vm: TaskCreateViewModel -> vm.state },
            vmScope = VmScope.Background,
        ) { scope ->
            TaskCreateViewModel(
                deps =
                    TaskCreateDeps(
                        createFromDraft =
                            CreateTaskFromDraftUseCase(
                                fakeTaskRepo,
                                FakeClock(taskNow),
                                TEST_TZ,
                                fakeCurrentUser,
                                fakeChecklistRepository,
                                fakeAttachmentRepository,
                                FakeUnitOfWork(),
                                MaterializeRecurringSeriesUseCase(fakeTaskRepo, FakeUnitOfWork(), FakeClock(taskNow)),
                            ),
                        logger = Logger.withTag("TaskCreateDiscardGuardTest"),
                        draftStore = draftStore,
                        writer = TaskDraftWriter(scope),
                    ),
                initialDueDate = null,
                draftKey = null,
                initialProjectId = initialProjectId,
                initialTagIds = emptySet(),
                scope = scope,
            )
        }.vm

    /**
     * No edit of any field reaches the draft after the discard.
     *
     * The rows a per-branch guard would have missed are the point: the priority,
     * the dates, the project, the tags, the recurrence, the checklist, the
     * attachment, the estimate and the pin all write into the draft, and the
     * draft is what the autosave stores.
     *
     * The checklist item and the attachment exist before the discard, so the
     * removal intents have something to remove: a guard that let the removal
     * through would change the draft that the next editor reads.
     */
    @Test
    fun `no edit reaches the draft after the discard`() =
        runTest {
            val vm = createVm()
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Thrown away"))
            vm.onIntent(TaskCreateIntent.AddChecklistItem("a step"))
            vm.onIntent(TaskCreateIntent.AddAttachmentUrl("https://example.com/file", null))
            advanceTimeBy(1_000)
            runCurrent()
            val discarded = vm.state.value.draft
            assertTrue(
                discarded.checklist.isNotEmpty() && discarded.attachments.isNotEmpty(),
                "the draft really holds a checklist item and an attachment: the removal " +
                    "intents below have something to remove",
            )

            vm.onIntent(TaskCreateIntent.Discard)
            runCurrent()

            // The text.
            vm.onIntent(TaskCreateIntent.TitleChanged("Late"))
            vm.onIntent(TaskCreateIntent.DescriptionChanged("Late description"))
            // The priority.
            vm.onIntent(TaskCreateIntent.SetPriority(TaskPriority.High))
            // The dates.
            vm.onIntent(TaskCreateIntent.SetDueDate(LocalDate(2026, 9, 20)))
            vm.onIntent(TaskCreateIntent.SetDueDates(setOf(LocalDate(2026, 9, 20))))
            vm.onIntent(TaskCreateIntent.SetDueTime(LocalTime(9, 30)))
            vm.onIntent(TaskCreateIntent.DueDateCleared)
            vm.onIntent(TaskCreateIntent.SetStartDate(LocalDate(2026, 9, 19)))
            vm.onIntent(TaskCreateIntent.SetStartTime(LocalTime(8, 0)))
            vm.onIntent(TaskCreateIntent.SetEndDate(LocalDate(2026, 9, 21)))
            vm.onIntent(TaskCreateIntent.SetEndTime(LocalTime(18, 0)))
            // The project and the tags.
            vm.onIntent(TaskCreateIntent.SetProject(ProjectId("project-1")))
            vm.onIntent(TaskCreateIntent.SetTags(listOf(TagId.fromString("tag-1"))))
            // The recurrence.
            vm.onIntent(
                TaskCreateIntent.SetRecurrence(
                    RecurrenceSpec.Interval(RecurrenceSpec.RecurrenceBase.FROM_DUE, 1, DateTimeUnit.WEEK),
                ),
            )
            // The checklist: the item that was there before the discard.
            vm.onIntent(TaskCreateIntent.AddChecklistItem("a step"))
            vm.onIntent(TaskCreateIntent.ToggleChecklistItem("step-1"))
            vm.onIntent(TaskCreateIntent.RemoveChecklistItem("step-1"))
            // The attachment: the one that was there before the discard.
            vm.onIntent(TaskCreateIntent.AddAttachmentUrl("https://example.com/file", null))
            vm.onIntent(TaskCreateIntent.RemoveAttachmentUrl("https://example.com/file"))
            // The estimate and the pin.
            vm.onIntent(TaskCreateIntent.SetEstimate(30))
            vm.onIntent(TaskCreateIntent.PinToggled)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                discarded,
                vm.state.value.draft,
                "a discarded draft takes no more edits: the next editor must not find one",
            )
        }

    /**
     * The save is refused too.
     *
     * A task that was just thrown away is not a task the person wants, and a
     * save that slipped through would create it — with the text the person
     * discarded.
     */
    @Test
    fun `a save during the discard does not create the task`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val vm = createVm(draftStore = GuardGatedClearDraftStore(gate))
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Thrown away"))
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            runCurrent()
            assertEquals(
                TaskCreateDiscardState.Discarding,
                vm.discardState.value,
                "the cleanup is still running",
            )

            vm.onIntent(TaskCreateIntent.SaveClicked)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                0,
                fakeTaskRepo.tasks.value.size,
                "the task the person threw away is not created behind their back",
            )

            gate.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()
        }

    /**
     * A failed cleanup closes the editor just as much as a running one.
     *
     * The draft is still in the store while the failure stands, so an edit that
     * got in would write it back — and the retry would then clear a draft the
     * person never asked to keep.
     */
    @Test
    fun `no edit reaches the draft after a failed cleanup`() =
        runTest {
            val vm = createVm(draftStore = GuardFailingClearDraftStore())
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Thrown away"))
            advanceTimeBy(1_000)
            runCurrent()
            val discarded = vm.state.value.draft

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(
                vm.discardState.value is TaskCreateDiscardState.Failed,
                "the cleanup failed: ${vm.discardState.value}",
            )

            vm.onIntent(TaskCreateIntent.SetPriority(TaskPriority.High))
            vm.onIntent(TaskCreateIntent.SetTags(listOf(TagId.fromString("tag-1"))))
            vm.onIntent(TaskCreateIntent.TitleChanged("Late"))
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                discarded,
                vm.state.value.draft,
                "a failed cleanup leaves the editor just as closed as a running one",
            )
        }

    /**
     * The retry runs the cleanup again — and only a failure earns one.
     */
    @Test
    fun `the retry runs the cleanup again after a failure and is ignored after a success`() =
        runTest {
            val store = GuardFlakyClearDraftStore(failuresBeforeSuccess = 1)
            val vm = createVm(draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            val events = mutableListOf<TaskCreateUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(
                vm.discardState.value is TaskCreateDiscardState.Failed,
                "the first attempt failed: ${vm.discardState.value}",
            )

            vm.onIntent(TaskCreateIntent.RetryDiscard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "the retry completes the discard exactly once: $events",
            )

            // A retry after a success has nothing to do — and it must not start a
            // second navigation.
            vm.onIntent(TaskCreateIntent.RetryDiscard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "a finished discard is not run again: $events",
            )
            job.cancel()
        }

    /**
     * A retry while the cleanup is running starts nothing.
     *
     * The cleanup is in flight and the draft is still in the store. A second
     * cleanup would clear the keys a second time — and the person has not
     * been asked for it, because nothing failed yet.
     */
    @Test
    fun `a retry while the cleanup is running starts no second cleanup`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val store = GuardGatedClearDraftStore(gate)
            val vm = createVm(draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Thrown away"))
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            runCurrent()
            val clearsWhileRunning = store.clearCount

            vm.onIntent(TaskCreateIntent.RetryDiscard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                TaskCreateDiscardState.Discarding,
                vm.discardState.value,
                "a retry while the cleanup runs changes nothing",
            )
            assertEquals(
                clearsWhileRunning,
                store.clearCount,
                "a retry while the cleanup runs starts no second cleanup",
            )

            gate.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()
        }

    /**
     * Before the discard, the editor is an editor.
     *
     * The guard closes the editor to every edit — and it must close it to
     * nobody before the discard: the edits land, the save creates the task,
     * and the task is in the repository afterwards.
     */
    @Test
    fun `editing and saving still work before the discard`() =
        runTest {
            val vm = createVm()
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Kept"))
            vm.onIntent(TaskCreateIntent.SetPriority(TaskPriority.High))
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals("Kept", vm.state.value.draft.title.text, "the title landed")
            assertEquals(TaskPriority.High, vm.state.value.draft.priority, "the priority landed")

            vm.onIntent(TaskCreateIntent.SaveClicked)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                fakeTaskRepo.tasks.value.size,
                "the save before the discard created the task",
            )
        }

    /**
     * The late edit of another field, while the cleanup is blocked.
     *
     * This is the whole defect in one row: the edit lands while the clear waits,
     * the autosave that follows it would store the draft again, and the next
     * editor would open the text the person threw away. The clear finishes after
     * the edit — and the store has to stay empty.
     */
    @Test
    fun `an edit of another field while the cleanup is blocked does not come back`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val store = GuardGatedClearDraftStore(gate)
            val projectId = ProjectId("project-1")
            val vm = createVm(initialProjectId = projectId, draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            val scopedKey = taskDraftStorageKey(null, projectId, emptySet())
            vm.onIntent(TaskCreateIntent.TitleChanged("Thrown away"))
            advanceTimeBy(1_000)
            runCurrent()
            val discarded = vm.state.value.draft

            vm.onIntent(TaskCreateIntent.Discard)
            runCurrent()
            assertEquals(
                TaskCreateDiscardState.Discarding,
                vm.discardState.value,
                "the cleanup waits for the store",
            )
            // What the store was written to from here on: the late edit must add
            // nothing to it.
            val savesAtDiscard = store.saveCount

            // The late edit of another field, while the clear is blocked.
            vm.onIntent(TaskCreateIntent.SetTags(listOf(TagId.fromString("tag-1"))))
            vm.onIntent(TaskCreateIntent.TitleChanged("Late"))
            advanceTimeBy(1_000)
            runCurrent()

            gate.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                discarded,
                vm.state.value.draft,
                "the late edit did not reach the draft the person threw away",
            )
            assertNull(
                store.load(scopedKey, TaskDraft.serializer()),
                "no autosave brought the discarded draft back after the cleanup",
            )
            assertEquals(
                savesAtDiscard,
                store.saveCount,
                "the store was written to after the discard: the autosave of the late edit went through",
            )
        }
}

/**
 * A draft store whose clear waits for a gate.
 *
 * The writes are counted: the point of the guard is not only that the draft in
 * the ViewModel does not change, but that nothing reaches the store either.
 */
private class GuardGatedClearDraftStore(private val gate: CompletableDeferred<Unit>) : DraftStore {
    private val delegate = FakeDraftStore()

    /** How many times something was written to the store. */
    var saveCount = 0
        private set

    /** How many times a key was cleared. */
    var clearCount = 0
        private set

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = delegate.load(key, deserializer)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) {
        saveCount++
        delegate.save(key, value, serializer)
    }

    override suspend fun clear(key: String) {
        clearCount++
        gate.await()
        delegate.clear(key)
    }

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}

/**
 * A draft store whose clear refuses to remove anything.
 */
private class GuardFailingClearDraftStore : DraftStore {
    private val delegate = FakeDraftStore()

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = delegate.load(key, deserializer)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) = delegate.save(key, value, serializer)

    override suspend fun clear(key: String): Unit = throw IllegalStateException("the store is down")

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}

/**
 * A draft store whose clear refuses the first calls and accepts the later ones.
 */
private class GuardFlakyClearDraftStore(private val failuresBeforeSuccess: Int) : DraftStore {
    private val delegate = FakeDraftStore()
    private var remainingFailures = failuresBeforeSuccess

    override suspend fun <T> load(
        key: String,
        deserializer: DeserializationStrategy<T>,
    ): T? = delegate.load(key, deserializer)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializer: SerializationStrategy<T>,
    ) = delegate.save(key, value, serializer)

    override suspend fun clear(key: String) {
        if (remainingFailures > 0) {
            remainingFailures--
            throw IllegalStateException("the store is down")
        }
        delegate.clear(key)
    }

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}
