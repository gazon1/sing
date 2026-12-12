@file:OptIn(ExperimentalTestApi::class)

package com.singularity.todo.feature.tasks.presentation.screen

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performTextInput
import androidx.navigation3.runtime.NavBackStack
import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.draft.DraftStore
import com.singularity.todo.core.draft.FakeDraftStore
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.nav.TasksRoute
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.feature.tasks.domain.state.TaskCreateSeed
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.presentation.nav.LocalTasksNavigator
import com.singularity.todo.feature.tasks.presentation.nav.TasksNavigator
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateDeps
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.helpers.ScreenWithOwners
import com.singularity.todo.test.helpers.awaitTag
import com.singularity.todo.test.helpers.awaitTagGone
import com.singularity.todo.test.helpers.clickTag
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import org.junit.jupiter.api.Tag
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * The discard flow of the create editor, as the person meets it.
 *
 * The protocol itself — the events, the states, the guard that refuses the edits
 * after the discard — belongs to `TaskCreateDiscardProtocolTest` and
 * `TaskCreateDiscardGuardTest`, which drive the ViewModel directly. This file
 * answers the question those files cannot: what the *screen* does while the
 * cleanup runs, and what it does when the cleanup fails.
 *
 * The screen is the real one, the ViewModel is the real one, and the only thing
 * the test owns is the draft store — the piece the discard protocol talks to.
 * The store is what the test gates, because the gate is the whole point: a
 * cleanup that finishes at once is a cleanup that was never observable in the
 * state that matters, the one where the person is still on the screen.
 *
 * The person's Back is the header's arrow: the platform back gesture is a no-op
 * on the desktop, and the arrow is the control the screen draws for it. What the
 * test proves about the second press is that there is no second press to make —
 * the editor and its arrow are off the screen while the cleanup is pending, and
 * the screen is still there when it finishes.
 */
@Tag("slow")
class TaskCreateDiscardScreenTest {
    /**
     * The editor waits for the cleanup, and leaves once it is through.
     *
     * The discarded draft is still in the store while the clear runs. An editor
     * that closed over it would let the next editor restore the text the person
     * threw away (#3380), so the screen holds: the editor is replaced by the
     * panel that says what is happening, and nothing navigates until the clear
     * is through.
     */
    @Test
    fun `the editor waits for the cleanup and leaves once it is through`() =
        runIsolatedComposeTest {
            val gate = CompletableDeferred<Unit>()
            val store = GatedClearDraftStore(gate)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var backCalls = 0
            val navigator = CountingTasksNavigator { backCalls++ }
            val created = mutableListOf<TaskDraft>()

            try {
                mountTaskCreate(store = store, scope = scope, navigator = navigator, created = created)

                // A dirty editor: the title the person typed is what the discard throws away.
                awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT).performTextInput("Buy milk")
                awaitTag(TestTags.TASK_EDITOR_SAVE)
                waitUntil(timeoutMillis = 5_000) { vm?.stateFlow?.value?.isDirty == true }

                // The person presses Back and confirms the discard through the real dialog.
                clickTag(TestTags.TOP_BAR_BACK_BUTTON)
                clickTag(TestTags.Dialog.CONFIRM)

                // The editor is off the screen: the panel says what the cleanup is doing.
                awaitTag(TestTags.TASK_CREATE_DISCARD_PANEL)
                awaitTagGone(TestTags.TASK_EDITOR_TITLE_INPUT)
                awaitTagGone(TestTags.TASK_EDITOR_SAVE)
                // The back control went with the editor, so there is nothing left to
                // leave the screen while the discarded draft is still in the store.
                awaitTagGone(TestTags.TOP_BAR_BACK_BUTTON)

                assertEquals(0, backCalls, "the screen waits for the cleanup before it leaves")
                assertTrue(created.isEmpty(), "no task is created by a discard")

                // The cleanup finishes: the screen leaves — once, and only once.
                gate.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { backCalls == 1 }
                waitForIdle()

                assertEquals(1, backCalls, "a finished cleanup leaves exactly once")
                assertTrue(created.isEmpty(), "a discarded draft creates no task")
            } finally {
                scope.cancel()
            }
        }

    /**
     * A failed cleanup keeps the editor closed, and the retry finishes the discard.
     *
     * The failed cleanup left the discarded draft in the store, so the editor
     * cannot come back: a save would create the task the person threw away, and
     * an editor that opened over the draft would restore it (#3380). The retry
     * is the only way out, and it leaves exactly once when the store is back.
     */
    @Test
    fun `a failed cleanup keeps the editor closed and the retry finishes the discard`() =
        runIsolatedComposeTest {
            val store = FlakyClearDraftStore(failuresBeforeSuccess = 1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            var backCalls = 0
            val navigator = CountingTasksNavigator { backCalls++ }
            val created = mutableListOf<TaskDraft>()

            try {
                mountTaskCreate(store = store, scope = scope, navigator = navigator, created = created)

                awaitTag(TestTags.TASK_EDITOR_TITLE_INPUT).performTextInput("Buy milk")
                awaitTag(TestTags.TASK_EDITOR_SAVE)
                waitUntil(timeoutMillis = 5_000) { vm?.stateFlow?.value?.isDirty == true }

                clickTag(TestTags.TOP_BAR_BACK_BUTTON)
                clickTag(TestTags.Dialog.CONFIRM)

                // The cleanup fails: the panel stays, and it offers the retry.
                awaitTag(TestTags.TASK_CREATE_DISCARD_PANEL)
                awaitTag(TestTags.TASK_CREATE_DISCARD_RETRY)

                assertEquals(0, backCalls, "a failed cleanup is not a finished discard")
                awaitTagGone(TestTags.TASK_EDITOR_TITLE_INPUT)
                awaitTagGone(TestTags.TASK_EDITOR_SAVE)
                awaitTagGone(TestTags.TOP_BAR_BACK_BUTTON)
                assertTrue(created.isEmpty(), "no task is created by a failed discard")

                // The retry clears the keys once more, and the screen leaves — once.
                clickTag(TestTags.TASK_CREATE_DISCARD_RETRY)
                waitUntil(timeoutMillis = 5_000) { backCalls == 1 }
                waitForIdle()

                assertEquals(1, backCalls, "the successful retry leaves exactly once")
                assertTrue(created.isEmpty(), "a discarded draft creates no task")
            } finally {
                scope.cancel()
            }
        }

    /** The ViewModel the screen resolved, once it has resolved one. */
    private var vm: TaskCreateViewModel? = null

    /**
     * Mounts the real create editor over the real ViewModel.
     *
     * The only thing the test owns is the draft store: the store is what the
     * discard protocol talks to, and gating it is how the test holds the cleanup
     * in the state that matters. Everything else — the screen, the ViewModel, the
     * navigator — is the production wiring.
     *
     * The ViewModel is built here rather than inside the binding, so the test
     * owns the scope the draft writes run on and can close it when the test ends.
     */
    private fun DesktopComposeUiTest.mountTaskCreate(
        store: DraftStore,
        scope: CoroutineScope,
        navigator: TasksNavigator,
        created: MutableList<TaskDraft>,
    ) {
        val viewModel =
            TaskCreateViewModel(
                deps =
                    TaskCreateDeps(
                        createFromDraft = { draft ->
                            created += draft
                            Either.Left(AppError.Persistence("the test refuses to create a task"))
                        },
                        logger = Logger.withTag("TaskCreateDiscardScreenTest"),
                        draftStore = store,
                        writer = TaskDraftWriter(scope),
                    ),
                initialDueDate = null,
                draftKey = null,
                initialProjectId = null,
                initialTagIds = emptySet(),
                crashReporter = NoOpCrashReportingPort(),
                scope = AutoCloseableCoroutineScope(scope.coroutineContext),
            )
        vm = viewModel

        setContent {
            KoinIsolatedContext(
                koinApplication {
                    modules(
                        module {
                            viewModel { (seed: TaskCreateSeed) ->
                                require(
                                    seed.initialDueDate == null &&
                                        seed.draftKey == null &&
                                        seed.initialProjectId == null &&
                                        seed.initialTagIds.isEmpty(),
                                ) { "the editor opens without a seed" }
                                viewModel
                            }
                            single<Clock> { FakeClock(Instant.parse("2026-09-16T09:00:00Z")) }
                            single<ProjectsRepository> { FakeProjectsRepository() }
                            single<InternalLinkRepository> { StubInternalLinkRepository() }
                        },
                    )
                },
            ) {
                CompositionLocalProvider(LocalTasksNavigator provides navigator) {
                    ScreenWithOwners {
                        TaskCreateScreen(initialDueDate = null)
                    }
                }
            }
        }
    }
}

/**
 * The navigator the create editor leaves through, counting the leaves.
 *
 * The count is the assertion: the screen leaves once, and a cleanup that has
 * not finished is not a leave at all.
 */
private class CountingTasksNavigator(private val onBack: () -> Unit) :
    TasksNavigator(
        backStack = NavBackStack(TasksRoute.Create(null)),
        onExitGraph = {},
    ) {
    override fun back() {
        onBack()
    }
}

/**
 * A draft store whose clear waits for a gate.
 *
 * The gate is what holds the cleanup in flight for as long as the test wants
 * it there — the state the person is on the screen in, with the discarded draft
 * still in the store.
 */
private class GatedClearDraftStore(private val gate: CompletableDeferred<Unit>) : DraftStore {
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
 * A draft store whose clear refuses the first attempts and accepts the later ones.
 *
 * The first attempt fails on one key and clears the others; the retry clears
 * every key again, and a key that was already cleared is harmless.
 */
private class FlakyClearDraftStore(private val failuresBeforeSuccess: Int) : DraftStore {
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
            error("the store is down")
        }
        delegate.clear(key)
    }

    override suspend fun clearPrefix(prefix: String) = delegate.clearPrefix(prefix)
}

/**
 * The internal-link picker the create editor resolves.
 *
 * The editor only asks it for link suggestions, and the discard never opens
 * that picker — the stub answers "nothing" so the screen can be mounted
 * without the whole search stack behind it.
 */
private class StubInternalLinkRepository : InternalLinkRepository {
    override suspend fun searchNotes(
        query: String,
        mode: SearchMode,
    ): List<Note> = emptyList()

    override suspend fun searchTasks(
        query: String,
        mode: SearchMode,
    ): List<Task> = emptyList()

    override suspend fun getBacklinkNotes(noteId: String): List<Note> = emptyList()

    override suspend fun getBacklinkTasks(taskId: String): List<Task> = emptyList()

    override suspend fun getNotesLinkingToTask(taskId: String): List<Note> = emptyList()
}
