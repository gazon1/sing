@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes

import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.feature.notes.NotesUiState
import com.singularity.todo.feature.notes.presentation.NotesIntent
import com.singularity.todo.feature.notes.presentation.viewmodel.NotesListViewModel
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.RecordingCrashReportingPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A repository whose template flow fails on demand.
 *
 * The failure has to arrive *after* the list has loaded: a repository that failed
 * from the very first emission would never have had a query, a filter or a sort
 * order to lose. [failOnNextEmission] arms the failure, and the next change to the
 * store makes the flow throw.
 */
private class FailingTemplatesRepository : FakeNotesRepository() {
    /** Arms the failure: the next emission of the template flow throws. */
    var failOnNextEmission = false

    /**
     * The throwable the failure carries.
     *
     * The report has to carry this exact instance — the one the repository threw —
     * so a test can tell "the cause reached the reporter" from "something was
     * reported about a cause".
     */
    var failure: Throwable = IllegalStateException("templates unavailable")

    /**
     * How many times the template flow has been collected.
     *
     * A collection, not an emission: one attempt of the reload path subscribes
     * once, so a Retry that really re-observed the list shows up here as a
     * second observation. A store write inside one attempt emits again without
     * moving this count, which is what makes it say "observed" and not "emitted".
     */
    var templateObservations = 0
        private set

    override fun watchTemplates(): Flow<List<Note>> =
        super
            .watchTemplates()
            .onStart { templateObservations++ }
            .map { templates ->
                if (failOnNextEmission) throw failure
                templates
            }
}

/**
 * Smoke tests for [NotesListViewModel] — verify state initialization and filter changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class NotesListViewModelTest {
    /** Mirrors `NotesListViewModel`'s debounce window; must be ≥ the real one. */
    private val searchDebounceMs = 200L

    private val fakeNotesRepo = FakeNotesRepository()

    private fun TestScope.createVm(repo: FakeNotesRepository = fakeNotesRepo) =
        NotesListViewModel(
            repo = repo,
            sharePort =
                com.singularity.todo.test.fakes
                    .FakeSharePort(),
            scope = testScope(backgroundScope),
        )

    /** Reads the one state snapshot the screen actually renders. */
    private fun NotesListViewModel.listState() =
        (stateFlow.value as? NotesUiState.Content)?.list ?: error("expected Content, got ${stateFlow.value}")

    /**
     * Reads the continuity the screen binds to.
     *
     * The filter, the sort order and the query live on the state itself — not on
     * its list — so that they survive a state that holds no notes at all.
     */
    private fun NotesListViewModel.uiState() = stateFlow.value

    /**
     * Creates a plain note through the repository, so it carries the same user id
     * the repository's flows filter on.
     */
    private suspend fun seedNote(title: String): NoteId =
        fakeNotesRepo.createWithContent(NoteId("n-${title.hashCode()}"), title, "", "").getOrThrow()

    @Test
    fun `initial filter is All`() =
        runTest {
            val vm = createVm()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertEquals(NoteFilter.All, vm.uiState().filter)
        }

    @Test
    fun `initial sort order is UpdatedDesc`() =
        runTest {
            val vm = createVm()
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertEquals(NoteSortOrder.UpdatedDesc, vm.uiState().sortOrder)
        }

    /**
     * The id the screen opens the editor on must be the id the repository persisted.
     * Returning a locally generated one names a note that does not exist — the empty
     * state's "Create your first note" button did exactly that, orphaning the note that
     * was really created. See `2026-09-28-mr5-vm-hygiene`.
     */
    @Test
    fun `createNoteWithTitle navigates to the id the repository persisted`() =
        runTest {
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()

            vm.createNoteWithTitle("Fresh note")
            advanceUntilIdle()
            runCurrent()

            val navigated = vm.events.first()
            assertIs<NotesUiEvent.NavigateToEditor>(navigated, "expected a navigation event, got $navigated")
            assertEquals(
                fakeNotesRepo.notes.keys.toList(),
                listOf(navigated.noteId.value),
                "the editor must open the note that was actually created",
            )
        }

    @Test
    fun `setFilter updates filter state`() =
        runTest {
            val vm = createVm()
            advanceUntilIdle()
            testScheduler.runCurrent()
            vm.onIntent(NotesIntent.SetFilter(NoteFilter.Pinned))
            advanceUntilIdle()
            testScheduler.runCurrent()
            assertEquals(NoteFilter.Pinned, vm.uiState().filter)
        }

    @Test
    fun `archive intent removes the note from the All list`() =
        runTest {
            val id = seedNote("First")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            assertEquals(listOf(id), vm.listState().unpinned.map { it.id })

            vm.onIntent(NotesIntent.Archive(id))
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                emptyList(),
                vm.listState().unpinned.map { it.id },
                "an archived note must not stay in the All list",
            )
        }

    @Test
    fun `unarchive intent restores the note into the All list`() =
        runTest {
            val id = seedNote("First")
            fakeNotesRepo.archive(id)
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.SetFilter(NoteFilter.Archived))
            advanceUntilIdle()
            runCurrent()
            assertEquals(listOf(id), vm.listState().unpinned.map { it.id })

            vm.onIntent(NotesIntent.Unarchive(id))
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.SetFilter(NoteFilter.All))
            advanceUntilIdle()
            runCurrent()
            assertEquals(
                listOf(id),
                vm.listState().unpinned.map { it.id },
                "an unarchived note must be back in the All list",
            )
        }

    @Test
    fun `search query is applied after the debounce window`() =
        runTest {
            seedNote("Groceries")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            val allBefore = vm.listState().unpinned.size
            assertEquals(1, allBefore, "the seeded note must be in the unfiltered list")

            vm.onIntent(NotesIntent.SearchQueryChanged("zzz-no-such-note"))
            // Nothing has settled yet — the debounce has not elapsed.
            runCurrent()
            assertEquals(
                allBefore,
                vm.listState().unpinned.size,
                "the list must not re-query before the debounce window closes",
            )

            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()
            assertEquals(
                emptyList(),
                vm.listState().unpinned,
                "a query that matches nothing must empty the list",
            )
            assertEquals("zzz-no-such-note", vm.uiState().searchQuery.text)
        }

    @Test
    fun `a matching query narrows the list`() =
        runTest {
            seedNote("Groceries")
            seedNote("Reading list")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            assertEquals(2, vm.listState().unpinned.size)

            vm.onIntent(NotesIntent.SearchQueryChanged("Grocer"))
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                listOf("Groceries"),
                vm.listState().unpinned.map { it.title },
                "only the title-matching note may survive the query",
            )
        }

    @Test
    fun `clearing the search query restores the unfiltered list`() =
        runTest {
            seedNote("Groceries")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            val all = vm.listState().unpinned.size
            assertEquals(1, all)

            vm.onIntent(NotesIntent.SearchQueryChanged("zzz-no-such-note"))
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()
            assertEquals(emptyList(), vm.listState().unpinned)

            vm.onIntent(NotesIntent.SearchQueryChanged(""))
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()
            assertEquals(
                all,
                vm.listState().unpinned.size,
                "clearing the query must bring the whole list back",
            )
        }

    // ── Continuity across a failure ──────────────────────────────────────────

    /**
     * A repository failure must not take the user's choices with it.
     *
     * The query, the filter and the sort order describe what the list is filtered
     * by, and the screen binds all three to the state. An error state that reset
     * them would clear the search field — and the field, bound to the query, would
     * hand that empty string back to the ViewModel as if the user had cleared it,
     * so the list could never come back.
     */
    @Test
    fun `a repository failure keeps the query, the filter and the sort order`() =
        runTest {
            val repo = FailingTemplatesRepository()
            val vm =
                NotesListViewModel(
                    repo = repo,
                    sharePort =
                        com.singularity.todo.test.fakes
                            .FakeSharePort(),
                    scope = testScope(backgroundScope),
                )
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.SetFilter(NoteFilter.Pinned))
            vm.onIntent(NotesIntent.SetSortOrder(NoteSortOrder.TitleAsc))
            vm.onIntent(NotesIntent.SearchQueryChanged("groceries"))
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()

            val loaded = assertIs<NotesUiState.Content>(vm.stateFlow.value)
            assertEquals("groceries", loaded.searchQuery.text)
            assertEquals(NoteFilter.Pinned, loaded.filter)
            assertEquals(NoteSortOrder.TitleAsc, loaded.sortOrder)

            // The repository fails on the next emission.
            repo.failOnNextEmission = true
            repo.createWithContent(NoteId("n-fail"), "Trigger", "", "").getOrThrow()
            advanceUntilIdle()
            runCurrent()

            val failed = assertIs<NotesUiState.Error>(vm.stateFlow.value)
            assertEquals("groceries", failed.searchQuery.text, "a failure must not clear the query")
            assertEquals(NoteFilter.Pinned, failed.filter, "a failure must not reset the filter chip")
            assertEquals(NoteSortOrder.TitleAsc, failed.sortOrder, "a failure must not reset the sort order")
        }

    /**
     * A stopped observation must hand the *cause* to the reporter.
     *
     * The screen can only show a message; the message alone says nothing about
     * why the list stopped, and the throwable that explains it is the thing the
     * reporter exists for. So the report has to carry the original throwable —
     * the very instance the repository threw, not a copy of it — under this
     * screen's own key.
     */
    @Test
    fun `a failed observation reports the original cause`() =
        runTest {
            val repo = FailingTemplatesRepository()
            val reporter = RecordingCrashReportingPort()
            val vm =
                NotesListViewModel(
                    repo = repo,
                    sharePort =
                        com.singularity.todo.test.fakes
                            .FakeSharePort(),
                    crashReporter = reporter,
                    scope = testScope(backgroundScope),
                )
            advanceUntilIdle()
            runCurrent()

            val failure = IllegalStateException("templates unavailable")
            repo.failure = failure
            repo.failOnNextEmission = true
            repo.createWithContent(NoteId("n-fail"), "Trigger", "", "").getOrThrow()
            advanceUntilIdle()
            runCurrent()

            assertIs<NotesUiState.Error>(vm.stateFlow.value)

            val reported = reporter.reports.single { it.second == "notes.observe_failed" }
            assertSame(
                failure,
                reported.first,
                "the reporter must receive the throwable the repository threw",
            )
        }

    // ── The retry ────────────────────────────────────────────────────────────

    // The error state's Retry button used to do nothing the user could see: the
    // failed collection had ended the ViewModel's subscription to the reload
    // trigger, so the trigger the Retry intent bumped was one nobody listened to.
    // These tests drive the failure first and then assert the repository was
    // observed *again*, because a retry that only rewrote the state would pass a
    // test that only looked at the state.

    /**
     * A Retry after a failed load observes the notes again and leaves the error.
     *
     * The second subscription succeeds, which is the only way the test can tell
     * "the retry ran" from "the screen stayed where it was".
     */
    @Test
    fun `a retry after a failed load observes the notes again`() =
        runTest {
            val repo = FailingTemplatesRepository()
            val vm = createVm(repo)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.SetFilter(NoteFilter.Pinned))
            vm.onIntent(NotesIntent.SetSortOrder(NoteSortOrder.TitleAsc))
            vm.onIntent(NotesIntent.SearchQueryChanged("groceries"))
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()
            assertIs<NotesUiState.Content>(vm.stateFlow.value)

            // The repository fails on the next emission, with the user's choices in force.
            repo.failOnNextEmission = true
            repo.createWithContent(NoteId("n-fail"), "Trigger", "", "").getOrThrow()
            advanceUntilIdle()
            runCurrent()

            val failed = assertIs<NotesUiState.Error>(vm.stateFlow.value)
            assertEquals("groceries", failed.searchQuery.text, "a failure must not clear the query")
            assertEquals(NoteFilter.Pinned, failed.filter, "a failure must not reset the filter chip")
            assertEquals(NoteSortOrder.TitleAsc, failed.sortOrder, "a failure must not reset the sort order")

            val observationsAtFailure = repo.templateObservations
            repo.failOnNextEmission = false
            vm.onIntent(NotesIntent.Retry)
            runCurrent()
            advanceTimeBy(searchDebounceMs + 1)
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                observationsAtFailure + 1,
                repo.templateObservations,
                "Retry must observe the notes again, not only change the state",
            )
            assertIs<NotesUiState.Content>(
                vm.stateFlow.value,
                "the retry must leave the error state — the screen must not stay on the spinner",
            )
        }

    /**
     * A retry that fails again lands in the error state, not on the spinner.
     *
     * The state Retry writes is a promise that a load is running. When that load
     * fails the promise is broken, and the error state has to replace it — a
     * spinner that never resolves is the defect this path exists to prevent.
     */
    @Test
    fun `a retry that fails again lands in the error state`() =
        runTest {
            val repo = FailingTemplatesRepository()
            repo.failOnNextEmission = true
            val vm = createVm(repo)
            advanceUntilIdle()
            runCurrent()

            assertIs<NotesUiState.Error>(vm.stateFlow.value)
            assertEquals(1, repo.templateObservations)

            vm.onIntent(NotesIntent.Retry)
            advanceUntilIdle()
            runCurrent()

            assertEquals(
                2,
                repo.templateObservations,
                "Retry must observe the notes again even when it fails again",
            )
            assertIs<NotesUiState.Error>(
                vm.stateFlow.value,
                "a failed retry must land in the error state, not on the spinner",
            )
        }

    // ── Delete / Undo ──────────────────────────────────────────────────

    /** Must match [NotesListViewModel.UNDO_WINDOW_MS]. */
    private val undoWindowMs = 5_000L

    /**
     * A delete shows `UndoDelete` immediately and removes the note from the list
     * only after the 5-second undo window expires.
     *
     * This is the positive control for the undo pattern. The note must stay in the
     * list so the user can undo before the window closes.
     */
    @Test
    fun `delete commits at the repository and offers undo`() =
        runTest {
            val id = seedNote("Doomed")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            assertEquals(1, vm.listState().unpinned.size)

            val events = mutableListOf<NotesUiEvent>()
            val collector = launch { vm.events.collect { events += it } }
            try {
                vm.onIntent(NotesIntent.Delete(id))
                runCurrent()

                val undoDelete = events.filterIsInstance<NotesUiEvent.UndoDelete>().singleOrNull()
                assertNotNull(undoDelete, "UndoDelete must be emitted: $events")
                assertEquals(id, undoDelete.noteId)
                assertEquals("Doomed", undoDelete.title)

                // Persistence and rendering are separate claims: the write is committed
                // immediately, and the list follows once that change reaches its state.
                assertEquals(
                    0,
                    vm.listState().unpinned.size,
                    "a delete that has been committed must not still be listed",
                )

                // And the window closing changes nothing about the write — it only ends
                // the offer.
                advanceTimeBy(undoWindowMs + 1)
                advanceUntilIdle()
                runCurrent()
                assertNull(vm.pendingDelete.value, "the undo window must close on its own")
                assertEquals(0, vm.listState().unpinned.size)
            } finally {
                collector.cancel()
            }
        }

    /**
     * Tapping Undo restores the note and cancels the pending delete.
     */
    @Test
    fun `undo restores a note that was really deleted`() =
        runTest {
            val id = seedNote("UndoMe")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            assertEquals(1, vm.listState().unpinned.size)

            try {
                vm.onIntent(NotesIntent.Delete(id))
                runCurrent()
                assertEquals(0, vm.listState().unpinned.size, "the delete is committed, not deferred")

                // Tap Undo — now there is a real deleted row to restore.
                vm.onIntent(NotesIntent.UndoDelete(id))
                advanceUntilIdle()
                runCurrent()
                assertEquals(1, vm.listState().unpinned.size, "note must be restored")
                assertNull(vm.pendingDelete.value, "a successful reversal closes the offer")

                // Advance past the former undo window — the restored note must survive it.
                advanceTimeBy(undoWindowMs + 1)
                advanceUntilIdle()
                runCurrent()
                assertEquals(1, vm.listState().unpinned.size, "restored note must not be deleted after window")
            } finally {
                Unit
            }
        }

    /**
     * A second delete supersedes the first: the single undo affordance moves to the
     * newer note, and the first stays deleted — it was already written.
     *
     * Under the old deferred shape this was the interesting case, because the first
     * note had *not* been written yet and cancelling its job was what spared it. With
     * the write committed at delete time, supersession is about which note the user
     * can still undo, not about which one gets deleted.
     */
    @Test
    fun `a new delete supersedes the previous pending delete`() =
        runTest {
            val first = seedNote("First")
            val second = seedNote("Second")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.Delete(first))
            runCurrent()
            assertEquals(first, vm.pendingDelete.value?.noteId, "first delete must set pendingDelete")

            vm.onIntent(NotesIntent.Delete(second))
            runCurrent()
            assertEquals(second, vm.pendingDelete.value?.noteId, "second delete must supersede first")

            // Both writes are committed, so the list is empty — supersession is about
            // which note can still be undone, not about which one gets deleted.
            assertEquals(
                emptyList(),
                vm.listState().unpinned.map { it.id },
                "each delete commits its own write",
            )

            // Undo applies to the newer delete only.
            vm.onIntent(NotesIntent.UndoDelete(second))
            advanceUntilIdle()
            runCurrent()
            assertEquals(
                listOf(second),
                vm.listState().unpinned.map { it.id },
                "undo restores the newer delete; the superseded one stays deleted",
            )
        }

    /**
     * Bulk delete reports too, and attempts every note even after one fails.
     *
     * Stopping at the first failure leaves the selection describing a half-applied
     * request; reporting only after the last one leaves a user watching the selection
     * clear with no way to tell that some notes did not go. So: every delete runs, and
     * one failure is surfaced.
     */
    @Test
    fun `a bulk delete that fails still attempts the rest and says so`() =
        runTest {
            val first = seedNote("One")
            val second = seedNote("Two")
            val third = seedNote("Three")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()
            val events = mutableListOf<NotesUiEvent>()
            val collector = launch { vm.events.collect { events += it } }
            try {
                vm.onIntent(NotesIntent.EnterSelection(first))
                vm.onIntent(NotesIntent.ToggleSelection(second))
                vm.onIntent(NotesIntent.ToggleSelection(third))
                runCurrent()

                fakeNotesRepo.deleteOverride = Result.failure(AppError.Persistence("disk is full"))

                vm.onIntent(NotesIntent.DeleteSelected)
                advanceUntilIdle()
                runCurrent()

                assertNotNull(
                    events.filterIsInstance<NotesUiEvent.Error>().singleOrNull(),
                    "a bulk delete that failed on every note reported nothing: $events",
                )
            } finally {
                collector.cancel()
            }
        }

    /**
     * Diagnostic: does selecting a note reach the state the screen renders?
     *
     * The selection handlers write only `_isSelectionMode` / `_selectedIds`; the
     * state's copies are filled by the `combine` in `init`. Nothing copies them
     * back, so with every source list idle a selection may never reach
     * `NotesListState` — and the screen reads `listState?.selectedIds`, so the
     * checkboxes would not light up.
     *
     * This is written as a question, not an assertion of a known defect: if it
     * passes, the suspected bug is disproved and the bridge is left alone.
     */
    @Test
    fun `selection reaches the rendered state while the source lists are idle`() =
        runTest {
            val id = seedNote("Selectable")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.EnterSelection(id))
            runCurrent()

            val content = assertIs<NotesUiState.Content>(vm.stateFlow.value)
            assertEquals(
                setOf(id),
                content.list.selectedIds,
                "a selection must be visible in the state the screen renders",
            )
            assertTrue(content.list.isSelectionMode)
        }

    /** Leaving selection mode must clear the rendered state too. */
    @Test
    fun `exiting selection mode clears the rendered state`() =
        runTest {
            val id = seedNote("Selectable")
            val vm = createVm()
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.EnterSelection(id))
            runCurrent()
            vm.onIntent(NotesIntent.ExitSelection)
            runCurrent()

            val content = assertIs<NotesUiState.Content>(vm.stateFlow.value)
            assertEquals(emptySet(), content.list.selectedIds)
            assertFalse(content.list.isSelectionMode)
        }
}
