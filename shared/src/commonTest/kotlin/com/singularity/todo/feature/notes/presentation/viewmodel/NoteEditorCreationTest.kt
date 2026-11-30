@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.domain.editor.NoteAiController
import com.singularity.todo.feature.projects.domain.port.ProjectsRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeIdGenerator
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakeProfileAwareCurrentUser
import com.singularity.todo.test.fakes.FakeProjectsRepository
import com.singularity.todo.test.fakes.FakeProposalRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The note editor's creation bookkeeping.
 *
 * The bug this pins: a note that is created while another note is still being
 * created never reaches the store. The writer's bookkeeping said "the note
 * exists" for whichever note it had created first, so the second note's write
 * took the update branch — and an update of a row that was never created writes
 * nothing. The note was simply not there.
 *
 * The invariant, stated once: **the writer knows which notes it created, per
 * note.** A creation that completes late marks its own note and no other, and
 * the hooks that clear the draft's flags speak about the note they wrote.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class NoteEditorCreationTest {
    private val emptyLinkRepo =
        object : InternalLinkRepository {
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

    private fun createVm(
        notesRepo: FakeNotesRepository = FakeNotesRepository(),
        scope: CoroutineScope,
    ): NoteEditor {
        val clock = FakeClock()
        val currentUser = FakeProfileAwareCurrentUser()
        val projects: ProjectsRepository = FakeProjectsRepository(currentUser)
        return NoteEditor(
            repo = notesRepo,
            linkRepo = emptyLinkRepo,
            idGen = FakeIdGenerator("note"),
            ai = NoteAiController(improveNote = null),
            proposals = FakeProposalRepository(clock),
            log = Logger.withTag("NoteEditor"),
            currentUser = currentUser,
            clock = clock,
            scope = AutoCloseableCoroutineScope(scope.coroutineContext),
        )
    }

    @Test
    fun `a second new note is created even when the first creation is still in flight`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val notesRepo = GatedNotesRepository().apply { createGate = gate }
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            val firstId = vm.createNote()
            vm.onIntent(NotesEditorIntent.EditBody("<p>First</p>"))
            runCurrent()
            // The create is in flight: it waits for the gate.
            vm.onIntent(NotesEditorIntent.SaveNow)
            runCurrent()

            // A second note becomes the current one while the first is still being created.
            val secondId = vm.createNote()
            vm.onIntent(NotesEditorIntent.EditBody("<p>Second</p>"))
            runCurrent()

            // The first create lands now — after the second note became the current one.
            gate.complete(Unit)
            notesRepo.createGate = null
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(NotesEditorIntent.SaveNow)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                2,
                notesRepo.createCalls,
                "each note is created exactly once, whatever the other one is doing",
            )
            assertNotNull(notesRepo.notes[firstId], "the first note exists")
            assertNotNull(notesRepo.notes[secondId], "the second note exists")
        }

    /**
     * A creation that succeeded must not be repeated because the write *after* it
     * failed.
     *
     * The note is created, and the outgoing links are written as a second, separate
     * repository operation. When that one fails, the editor reports the failure and
     * stays open — and the next save must UPDATE the row the first save created, not
     * create it a second time. The writer's bookkeeping says which notes it created,
     * so the retry takes the update branch.
     */
    @Test
    fun `a failed outgoing-links write does not create the note a second time`() =
        runTest {
            val notesRepo = GatedNotesRepository()
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            val id = vm.createNote()
            vm.onIntent(NotesEditorIntent.EditBody("<p>Created once</p>"))
            runCurrent()

            // The creation succeeds; the outgoing-links write that follows it fails.
            notesRepo.setOutgoingLinksOverride = Result.failure(IllegalStateException("links are down"))
            vm.onIntent(NotesEditorIntent.SaveNow)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                notesRepo.createCalls,
                "the note is created once, before the outgoing-links write fails",
            )
            assertNotNull(notesRepo.notes[id], "the note exists even though the save reported a failure")

            // The retry: the links can be written now. The row is already there, so
            // the note must be updated, not created a second time.
            notesRepo.setOutgoingLinksOverride = null
            vm.onIntent(NotesEditorIntent.SaveNow)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                1,
                notesRepo.createCalls,
                "the retry updates the note the first save created; it does not create it again",
            )
            assertEquals(
                "<p>Created once</p>",
                notesRepo.notes[id]?.bodyHtml,
                "the retry wrote the text to the row that was already there",
            )
        }
}

/** Counts the creates and can hold one of them until the test releases it. */
private open class GatedNotesRepository : FakeNotesRepository() {
    var createCalls = 0

    /** Holds a create until the test releases it. */
    var createGate: CompletableDeferred<Unit>? = null

    override suspend fun createWithContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<NoteId> {
        createCalls += 1
        createGate?.await()
        return super.createWithContent(id, title, bodyMarkdown, bodyHtml)
    }
}
