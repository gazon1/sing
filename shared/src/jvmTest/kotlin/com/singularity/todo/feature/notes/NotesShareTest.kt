package com.singularity.todo.feature.notes

import com.singularity.todo.core.coroutines.testScope
import com.singularity.todo.core.files.ShareOutcome
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.feature.notes.presentation.NotesIntent
import com.singularity.todo.feature.notes.presentation.viewmodel.NotesListViewModel
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeSharePort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for the note Share of the notes list.
 *
 * The share must carry the note's own text — title *and* body — and what the
 * platform did with it must come back as an event, so the screen can say something
 * about it instead of the action looking like it did nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class NotesShareTest {
    private val repo = FakeNotesRepository()

    private fun TestScope.createVm(sharePort: SharePort) =
        NotesListViewModel(
            repo = repo,
            sharePort = sharePort,
            scope = testScope(backgroundScope),
        )

    @Test
    fun `sharing a note hands its title and its body to the platform`() =
        runTest {
            val sharePort = FakeSharePort()
            val id = repo.createWithContent(NoteId("n1"), "Shopping list", "Milk", "").getOrThrow()
            val vm = createVm(sharePort)
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.Share(id))
            advanceUntilIdle()
            runCurrent()

            val shared = assertNotNull(sharePort.lastShare, "the share never reached the platform")
            assertEquals("Shopping list", shared.first, "the subject is not the note's title")
            assertTrue(shared.second.contains("Milk"), "the body was dropped: ${shared.second}")
        }

    @Test
    fun `the outcome of a share comes back as an event the screen can say something about`() =
        runTest {
            val sharePort = FakeSharePort(outcome = ShareOutcome.CopiedToClipboard)
            val id = repo.createWithContent(NoteId("n1"), "Shopping list", "Milk", "").getOrThrow()
            val vm = createVm(sharePort)
            val events = mutableListOf<NotesUiEvent>()
            val collector = launch { vm.events.collect { events += it } }
            advanceUntilIdle()
            runCurrent()

            vm.onIntent(NotesIntent.Share(id))
            advanceUntilIdle()
            runCurrent()

            val finished =
                events.filterIsInstance<NotesUiEvent.ShareFinished>().singleOrNull()
                    ?: error("the outcome of the share never came back: $events")
            assertEquals(ShareOutcome.CopiedToClipboard, finished.outcome)
            collector.cancel()
        }
}
