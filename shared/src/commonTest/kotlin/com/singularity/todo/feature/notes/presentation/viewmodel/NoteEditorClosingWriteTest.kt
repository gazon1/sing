@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.domain.NoteContentMapper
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
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

/**
 * The note editor's closing write against a write that is already in flight.
 *
 * The guarantee: **the closing write is the last write.** The editor autosaves, so a
 * write of the note may be running while the user leaves — the autosave the debounce
 * emitted. The closing write queues behind it, the running write lands first, and the
 * closing write follows it. The store ends on the text the editor showed.
 *
 * What must not happen is a write *after* the closing write: it would carry an older
 * snapshot and put the older text back into the store, with the editor already gone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class NoteEditorClosingWriteTest {
    private val testUserId = UserId("test-user")

    private val testNote =
        Note(
            id = NoteId("note-1"),
            userId = testUserId,
            title = "Test Note",
            bodyHtml = "<p>Hello world</p>",
            wordCount = 2,
            charCount = 11,
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
        )

    /**
     * A second note that holds the same text as [testNote] once it is edited.
     *
     * Its body is stored as markdown, so the editor shows html the store does not
     * hold yet — the write is what puts it there.
     */
    private val twinNote =
        Note(
            id = NoteId("note-2"),
            userId = testUserId,
            title = "Shared",
            bodyMarkdown = "Hello world",
            bodyHtml = null,
            wordCount = 2,
            charCount = 11,
            createdAt = Clock.System.now(),
            updatedAt = Clock.System.now(),
        )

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
        notesRepo: FakeNotesRepository,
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

    /**
     * An autosave that is in flight when the editor closes does not overwrite the
     * closing write.
     *
     * The autosave holds the writer's lock while the user types the last word and
     * leaves. The closing write queues behind it, the running autosave lands, and the
     * closing write follows — so the store ends on the newest text.
     */
    @Test
    fun `an autosave in flight when the editor closes does not overwrite the closing write`() =
        runTest {
            val notesRepo = BlockingNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            val left = mutableListOf<NotesUiEvent>()
            backgroundScope.launch {
                vm.events
                    .filterIsInstance<NotesUiEvent.NavigateBack>()
                    .collect { left += it }
            }
            runCurrent()

            vm.openEditor(testNote.id.value)
            advanceTimeBy(1_000)
            runCurrent()

            // From now on a write waits in the repository: the autosave that is
            // about to fire will be in flight when the editor closes.
            notesRepo.gate = CompletableDeferred()

            // The user types; the debounce fires and the autosave takes the writer's
            // lock — and waits in the repository.
            vm.onIntent(NotesEditorIntent.EditTitle("first"))
            advanceTimeBy(1_000)
            runCurrent()
            notesRepo.writeStarted.await()

            // The user types again while that write is still in flight.
            vm.onIntent(NotesEditorIntent.EditTitle("second"))
            runCurrent()

            // The editor is closed while the autosave is still in flight.
            vm.closeEditor()
            runCurrent()

            // The autosave lands, and the closing write follows it.
            notesRepo.gate?.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                "second",
                notesRepo.notes[testNote.id.value]?.title,
                "the store ends on the text the editor showed",
            )
            assertEquals(
                listOf("Test Note", "first", "second"),
                notesRepo.writes.toList(),
                "the closing write is the last write",
            )
            assertEquals(1, left.size, "the editor leaves once, after the write")

            // The editor is gone. A save that comes after the close must not write.
            vm.onIntent(NotesEditorIntent.SaveNow)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                listOf("Test Note", "first", "second"),
                notesRepo.writes.toList(),
                "nothing lands after the closing write",
            )
        }

    /**
     * A second note with the same text is not settled by the first note's closing write.
     *
     * The closing write compares the draft it wrote with the draft on screen to decide
     * whether it may stop. Two notes can hold the same text, so the comparison has to
     * ask about the *note* as well: a comparison that only looked at the text called
     * the second note settled, and the editor left without writing it.
     */
    @Test
    fun `a second note with the same text is not settled by the first note's closing write`() =
        runTest {
            // The twin keeps its text as markdown: the editor shows the html, and the
            // write puts the html into the store — that is where the difference shows.
            val sharedHtml = NoteContentMapper.toHtml("Hello world")
            val notesRepo = BlockingNotesRepository()
            notesRepo.seed(testNote.copy(bodyHtml = sharedHtml))
            notesRepo.seed(twinNote)
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)
            runCurrent()

            vm.openEditor(testNote.id.value)
            runCurrent()

            // The user renames the note: the draft is dirty, and the debounce has not
            // fired yet.
            vm.onIntent(NotesEditorIntent.EditTitle(twinNote.title))
            runCurrent()

            // From now on a write waits in the repository: the closing write will be in
            // flight when the editor moves on to the second note.
            notesRepo.gate = CompletableDeferred()

            vm.closeEditor()
            runCurrent()
            notesRepo.writeStarted.await()

            // While the closing write is in flight, the editor holds another note —
            // one with the same text.
            vm.openEditor(twinNote.id.value)
            runCurrent()

            // The closing write lands.
            notesRepo.gate?.complete(Unit)
            runCurrent()

            assertEquals(
                sharedHtml,
                notesRepo.notes[twinNote.id.value]?.bodyHtml,
                "the note the editor holds is written, even when its text equals the note that was written",
            )
        }
}

/**
 * A notes repository whose content writes wait for a gate, and which records the
 * titles that reached it.
 */
private class BlockingNotesRepository : FakeNotesRepository() {
    /** Holds a write until the test releases it. */
    var gate: CompletableDeferred<Unit>? = null

    /** Completes when a write reaches the repository. */
    val writeStarted = CompletableDeferred<Unit>()

    /** The titles that reached the repository, in the order they arrived. */
    val writes = mutableListOf<String>()

    override suspend fun updateContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<Unit> {
        writes += title
        writeStarted.complete(Unit)
        gate?.await()
        return super.updateContent(id, title, bodyMarkdown, bodyHtml)
    }
}
