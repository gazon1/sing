package com.singularity.todo.feature.tasks

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.draft.UserScopedDraftStore
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.feature.tasks.domain.model.TaskId
import com.singularity.todo.feature.tasks.domain.state.TaskCreateIntent
import com.singularity.todo.feature.tasks.domain.state.TaskDraft
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateDeps
import com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateViewModel
import com.singularity.todo.feature.tasks.presentation.viewmodel.slot.TaskDraftWriter
import com.singularity.todo.test.fakes.RecordingDraftStore
import com.singularity.todo.test.fakes.SwitchableCurrentUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The profile a draft belongs to, while the editor that owns it is alive.
 *
 * ## The defect this pins
 *
 * A draft is the editor's own unfinished work, and it belongs to the profile the
 * editor was opened under. The editor outlives a profile switch: the switcher is
 * a menu entry, so opening it *switches the tab* and leaves the editor's tab
 * stack — and its ViewModel — standing. The editor therefore keeps autosaving
 * after the switch, and the store it wrote through read the ambient identity at
 * the moment of every write. The autosave that fired after the switch landed in
 * the *new* profile's namespace: the draft of one profile showed up in the
 * other one's, and the editor the user came back to restored the wrong text
 * (#3615).
 *
 * ## What the fix is
 *
 * The editor holds a store that is *bound* to the identity it was opened under
 * ([com.singularity.todo.core.draft.DraftStore.bindToSession]). Every write of
 * the session — the autosave, the restore, the discard cleanup — goes through
 * that handle, so the session's draft stays in the session's profile.
 *
 * The tests below are written so that they fail against the unbound store: each
 * one asserts the namespace of the key the store was asked to write under.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class TaskCreateDraftOwnershipTest {
    private val alice = UserId("alice")
    private val bob = UserId("bob")

    /** The identity the app is under; the switch moves it. */
    private val active = SwitchableCurrentUser(alice)

    /** The store behind the user-scoped one: it remembers the keys it was given. */
    private val delegate = RecordingDraftStore()

    /** The store of one profile, over the shared delegate. */
    private fun storeOf(userId: UserId) = UserScopedDraftStore(SwitchableCurrentUser(userId), delegate)

    private fun createVm(scope: CoroutineScope): TaskCreateViewModel {
        val deps =
            TaskCreateDeps(
                createFromDraft = { Either.Right(TaskId("task-1")) },
                logger = Logger.withTag("TaskCreateOwnershipTest"),
                draftStore = UserScopedDraftStore(active, delegate),
                writer = TaskDraftWriter(scope),
            )
        return TaskCreateViewModel(
            deps = deps,
            initialDueDate = null,
            draftKey = null,
            scope = AutoCloseableCoroutineScope(scope.coroutineContext),
        )
    }

    /**
     * The editor writes into the namespace of the profile it was opened under.
     *
     * The switch happens between the keystroke and the debounce that follows it,
     * so the write is asked for under one profile and performed under another.
     */
    @Test
    fun `the editor writes into the namespace of the profile it was opened in`() =
        runTest {
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.TitleChanged("Alice's task"))
            active.switchTo(bob)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                listOf("alice:$KEY"),
                delegate.writtenKeys,
                "the draft of the session belongs to the profile the session was opened in",
            )
        }

    /**
     * The editor does not read another profile's draft.
     *
     * The other profile's draft sits under the very key this editor restores
     * from. The editor was opened under the first profile, so the draft it opens
     * with is empty — the other profile's text is not its own.
     */
    @Test
    fun `the editor does not restore another profile's draft`() =
        runTest {
            storeOf(bob).save(
                KEY,
                TaskDraft(title = FieldOwnedText.empty().seeded("Bob's task")),
                TaskDraft.serializer(),
            )

            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                "",
                vm.state.value.draft.title.text,
                "the editor must not open with another profile's draft",
            )
        }

    /**
     * The discard clears the session's draft and leaves the other profile's alone.
     *
     * The cleanup runs on the writer's scope, so it happens after the request and
     * outlives the editor — and it clears the key in the *session's* namespace.
     */
    @Test
    fun `the discard clears the session's draft and leaves another profile's alone`() =
        runTest {
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            vm.onIntent(TaskCreateIntent.TitleChanged("Alice's task"))
            advanceTimeBy(1_000)
            runCurrent()

            // The other profile has a draft under the same key.
            storeOf(bob).save(
                KEY,
                TaskDraft(title = FieldOwnedText.empty().seeded("Bob's task")),
                TaskDraft.serializer(),
            )

            vm.onIntent(TaskCreateIntent.Discard)
            advanceTimeBy(1_000)
            runCurrent()

            assertTrue(
                delegate.clearedKeys.contains("alice:$KEY"),
                "the discarded draft is the session's own, and it is cleared: ${delegate.clearedKeys}",
            )
            assertFalse(
                delegate.clearedKeys.contains("bob:$KEY"),
                "the other profile's draft is not this session's to clear: ${delegate.clearedKeys}",
            )
        }

    /**
     * The cleanup of the discard outlives the editor.
     *
     * The cleanup runs on the writer's scope, not on the editor's: an editor that
     * is torn down while its discard is in flight must not cancel the clear, or
     * the text the person threw away comes back in the next editor (#3380).
     */
    @Test
    fun `the discard cleanup outlives the editor`() =
        runTest {
            // Its own job, so that cancelling the editor does not cancel the
            // writer's scope: the cleanup has to survive the editor's teardown.
            val editorScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob())
            val vm =
                TaskCreateViewModel(
                    deps =
                        TaskCreateDeps(
                            createFromDraft = { Either.Right(TaskId("task-1")) },
                            logger = Logger.withTag("TaskCreateOwnershipTest"),
                            draftStore = UserScopedDraftStore(active, delegate),
                            // The writer's scope is not the editor's: the cleanup has to
                            // survive the editor's teardown.
                            writer = TaskDraftWriter(backgroundScope),
                        ),
                    initialDueDate = null,
                    draftKey = null,
                    scope = AutoCloseableCoroutineScope(editorScope.coroutineContext),
                )
            advanceTimeBy(1_000)
            runCurrent()
            vm.onIntent(TaskCreateIntent.TitleChanged("Alice's task"))
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(TaskCreateIntent.Discard)
            editorScope.cancel()
            advanceTimeBy(1_000)
            runCurrent()

            assertTrue(
                delegate.clearedKeys.contains("alice:$KEY"),
                "the cleanup must not be cancelled by the editor's teardown: ${delegate.clearedKeys}",
            )
        }

    /**
     * The profile the editor was opened under restores its draft after the user
     * switches back.
     *
     * The positive control of the whole file: a session that pins its namespace
     * must not lose the draft it had. Without it, a "the draft stayed put" test
     * would also pass for a store that threw the draft away.
     */
    @Test
    fun `the profile the editor was opened under restores its draft after switching back`() =
        runTest {
            val vm = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()
            vm.onIntent(TaskCreateIntent.TitleChanged("Alice's task"))
            advanceTimeBy(1_000)
            runCurrent()

            active.switchTo(bob)
            active.switchTo(alice)

            val reopened = createVm(backgroundScope)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                "Alice's task",
                reopened.state.value.draft.title.text,
                "the draft of the profile must be there when the user comes back to it",
            )
        }

    private companion object {
        /** The key the create editor restores from when it was opened without one. */
        const val KEY = "task_create_draft"
    }
}
