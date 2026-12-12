@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.tasks

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.feature.projects.domain.model.ProjectId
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
 * The discard protocol of the create editor.
 *
 * The editor leaves on the event, not on the request: the discarded draft is
 * still in the store when the cleanup failed, and an editor that closed over
 * it would let the next editor restore the text the person threw away (#3380).
 *
 * The rows live here, in `commonTest`, apart from the behavior matrix of
 * `TaskCreateDraftBehaviorTest`: the matrix owns the editor's own promises,
 * this file owns the protocol that outlives the editor.
 */
@Tag("fast")
class TaskCreateDiscardProtocolTest {
    /**
     * A fixed instant, so a draft that resolves `DueDateOption.Today` gets a date
     * this file can state.
     */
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

    /**
     * The editor under test.
     */
    private fun TestScope.createVm(
        initialProjectId: ProjectId? = null,
        draftKey: String? = null,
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
                        logger = Logger.withTag("TaskCreateDiscardProtocolTest"),
                        draftStore = draftStore,
                        writer = TaskDraftWriter(scope),
                    ),
                initialDueDate = null,
                draftKey = draftKey,
                initialProjectId = initialProjectId,
                initialTagIds = emptySet(),
                scope = scope,
            )
        }.vm

    /**
     * The screen leaves on the event, not on the request.
     *
     * A request that only asks for the cleanup says nothing about whether it
     * worked: the discarded draft is still in the store when the clear failed,
     * and an editor that closed over it would let the next editor restore the
     * text the person threw away (#3380).
     */
    @Test
    fun `a successful discard emits the DiscardCompleted event exactly once`() =
        runTest {
            val vm = createVm()
            advanceTimeBy(1_000)
            runCurrent()

            val events = mutableListOf<TaskCreateUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "the screen is told once that the discard finished: $events",
            )
            assertEquals(
                TaskCreateDiscardState.Idle,
                vm.discardState.value,
                "a finished discard leaves no failure behind",
            )
            job.cancel()
        }

    /**
     * A cleanup that has not finished yet is not a finished discard.
     *
     * The editor stays on screen while the clear is blocked: the discarded
     * draft is still in the store, and leaving now is exactly what lets the
     * next editor restore it.
     */
    @Test
    fun `a blocked clear does not complete the discard`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val store = ProtocolGatedClearDraftStore(gate)
            val vm = createVm(draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            val events = mutableListOf<TaskCreateUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            runCurrent()

            assertEquals(
                TaskCreateDiscardState.Discarding,
                vm.discardState.value,
                "the editor knows the cleanup is running",
            )
            assertEquals(
                0,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "a blocked clear is not a completed discard: $events",
            )

            gate.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "the discard completes once the clear is through: $events",
            )
            job.cancel()
        }

    /**
     * A failed cleanup is a failure the person has to see.
     *
     * The editor stays open, the state says what happened, and no event claims
     * a successful discard: the draft is still in the store, and the next
     * editor would restore it.
     */
    @Test
    fun `a failed clear does not complete the discard and reports the failure`() =
        runTest {
            val store = ProtocolFailingClearDraftStore()
            val vm = createVm(draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            val events = mutableListOf<TaskCreateUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                0,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "a failed clear is not a completed discard: $events",
            )
            val failed = vm.discardState.value
            assertTrue(
                failed is TaskCreateDiscardState.Failed,
                "the failure reaches the screen: ${vm.discardState.value}",
            )
            assertTrue(
                (failed as TaskCreateDiscardState.Failed).message.isNotBlank(),
                "the failure carries a message the person can read",
            )
            job.cancel()
        }

    /**
     * The retry clears every key once more.
     *
     * The clears are idempotent, so a retry after a partial failure is safe:
     * the key that failed the first time is cleared, and the keys that were
     * cleared already are cleared again without a word.
     */
    @Test
    fun `a retry after a failed clear clears every key and completes the discard`() =
        runTest {
            val store = ProtocolFlakyClearDraftStore(failuresBeforeSuccess = 1)
            val explicitKey = "explicit-task-create"
            val projectId = ProjectId("project-1")
            val vm = createVm(initialProjectId = projectId, draftKey = explicitKey, draftStore = store)
            advanceTimeBy(1_000)
            runCurrent()

            val scopedKey = taskDraftStorageKey(explicitKey, projectId, emptySet())
            val keys = listOf(scopedKey, explicitKey, TaskCreateDeps.DRAFT_KEY).distinct()
            val draft = vm.state.value.draft
            keys.forEach { key ->
                store.save(key, draft, TaskDraft.serializer())
            }

            val events = mutableListOf<TaskCreateUiEvent>()
            val job = launch { vm.events.collect { events += it } }
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(
                0,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "the first attempt failed: $events",
            )

            vm.onIntent(TaskCreateIntent.RetryDiscard)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                events.filterIsInstance<TaskCreateUiEvent.DiscardCompleted>().size,
                "the retry completes the discard exactly once: $events",
            )
            keys.forEach { key ->
                assertNull(
                    store.load(key, TaskDraft.serializer()),
                    "the retry clears $key",
                )
            }
            job.cancel()
        }
}

/**
 * A draft store whose clear refuses to remove anything.
 */
private class ProtocolFailingClearDraftStore : DraftStore {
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
 * A draft store whose clear waits for a gate.
 */
private class ProtocolGatedClearDraftStore(private val gate: CompletableDeferred<Unit>) : DraftStore {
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

    override suspend fun clear(key: String) {
        gate.await()
        delegate.clear(key)
    }

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}

/**
 * A draft store whose clear refuses the first calls and accepts the later ones.
 *
 * The first clear of the failed attempt is enough to leave one key in the
 * store, and the retry has to clear it — the retry clears every key again, and
 * a clear that already happened is harmless.
 */
private class ProtocolFlakyClearDraftStore(private val failuresBeforeSuccess: Int) : DraftStore {
    private val delegate = FakeDraftStore()
    private var remainingFailures = failuresBeforeSuccess

    override suspend fun <T> load(
        key: String,
        deserializationStrategy: DeserializationStrategy<T>,
    ): T? = delegate.load(key, deserializationStrategy)

    override suspend fun <T> save(
        key: String,
        value: T,
        serializationStrategy: SerializationStrategy<T>,
    ) = delegate.save(key, value, serializationStrategy)

    override suspend fun clear(key: String) {
        if (remainingFailures > 0) {
            remainingFailures--
            throw IllegalStateException("the store is down")
        }
        delegate.clear(key)
    }

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}
