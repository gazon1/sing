@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.notes.EditorState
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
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
        editorScope: AutoCloseableCoroutineScope = AutoCloseableCoroutineScope(scope.coroutineContext),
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
            scope = editorScope,
        )
    }

    /**
     * Closing the editor is a write, not a discard (#2724).
     *
     * The body typed inside the autosave's debounce window used to be dropped: the
     * editor reverted the draft to the last checkpoint, and the pending autosave
     * then wrote the *old* body over the new one. Closing now writes what the user
     * typed — and the screen leaves only after that write succeeded, so the write
     * cannot be cancelled by the pop that asked for it.
     *
     * The test ends with the editor's own scope cancelled, the way the navigation
     * pop cancels it: the write has to be in the store *before* the pop, and nothing
     * that comes after it may put the older text back.
     */
    @Test
    fun `closing the editor inside the autosave debounce writes the typed body`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            // The editor's own scope, a child of the test's: the pop cancels it, and
            // cancelling it must not cancel the test itself.
            val editorJob = SupervisorJob(backgroundScope.coroutineContext[Job])
            val editorScope = AutoCloseableCoroutineScope(backgroundScope.coroutineContext + editorJob)
            val vm =
                createVm(
                    notesRepo = notesRepo,
                    scope = backgroundScope,
                    editorScope = editorScope,
                )

            val left = mutableListOf<NotesUiEvent>()
            val job =
                launch {
                    vm.events
                        .filterIsInstance<NotesUiEvent.NavigateBack>()
                        .collect { left += it }
                }
            runCurrent() // ensure the collector is subscribed before the close

            vm.openEditor(testNote.id.value)
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(NotesEditorIntent.EditBody("<p>Typed inside the debounce</p>"))
            runCurrent()
            advanceTimeBy(100) // well inside the 500 ms debounce window

            val dirtyState = vm.stateFlow.value.draft
            assertIs<EditorState.Editing>(dirtyState)
            assertTrue(dirtyState.isDirty)

            vm.closeEditor()
            runCurrent()

            assertEquals(
                "<p>Typed inside the debounce</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the body typed inside the debounce window is written when the editor closes",
            )
            assertEquals(
                1,
                left.size,
                "the editor leaves only after the closing write succeeded",
            )

            // The pop cancels the editor's scope. The write is already in the store,
            // and the autosave the debounce still holds — it carries the older
            // snapshot — must not land after it.
            editorScope.close()
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                "<p>Typed inside the debounce</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the text stays what the user typed after the pop cancelled the editor's scope",
            )
            job.cancel()
        }

    /**
     * The editor leaves once.
     *
     * The navigation event is queued, not delivered: between the write that
     * succeeded and the pop that follows it, a second back press can still reach
     * the editor. It must not queue a second navigation — the screen would pop
     * twice, and the user would fall two entries back instead of one.
     */
    @Test
    fun `a second back press after a successful close does not leave the editor twice`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            val events = mutableListOf<NotesUiEvent>()
            val job =
                launch {
                    vm.events.collect { events += it }
                }
            runCurrent()

            vm.openEditor(testNote.id.value)
            advanceTimeBy(1_000)
            runCurrent()
            vm.onIntent(NotesEditorIntent.EditBody("<p>Written once</p>"))
            runCurrent()

            vm.closeEditor()
            runCurrent()

            assertEquals(
                1,
                events.count { it is NotesUiEvent.NavigateBack },
                "the editor leaves after the write that succeeded",
            )

            // The screen has not been popped yet — the event is still in flight.
            vm.closeEditor()
            runCurrent()

            assertEquals(
                1,
                events.count { it is NotesUiEvent.NavigateBack },
                "the second back press does not queue a second navigation",
            )
            job.cancel()
        }

    /**
     * A closing write that fails must not take the text with it.
     *
     * The write happens before the screen leaves, so a failure can still be reported
     * to a user who still sees what they typed — and the next back press writes
     * again. The alternative, a write on a scope that outlives the screen, could
     * only log the failure: the screen was already gone and the text was already
     * lost.
     */
    @Test
    fun `a failed closing write keeps the editor open and the next back press writes the text`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            notesRepo.updateContentOverride = Result.failure(IllegalStateException("storage is full"))
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            val events = mutableListOf<NotesUiEvent>()
            val job =
                launch {
                    vm.events.collect { events += it }
                }
            runCurrent()

            vm.openEditor(testNote.id.value)
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(NotesEditorIntent.EditBody("<p>Text that must survive</p>"))
            runCurrent()

            vm.closeEditor()
            runCurrent()

            assertTrue(
                events.none { it is NotesUiEvent.NavigateBack },
                "the editor must not leave over a write that failed",
            )
            assertTrue(
                events.any { it is NotesUiEvent.SaveFailed },
                "the failed write is reported to the user",
            )
            val state = vm.stateFlow.value.draft
            assertIs<EditorState.Editing>(state)
            assertTrue(state.isDirty, "the text is still the user's to retry with")

            // The storage works again. The next back press is the retry: it writes
            // the text the user still sees and leaves the editor — once.
            notesRepo.updateContentOverride = null
            vm.closeEditor()
            runCurrent()

            assertEquals(
                "<p>Text that must survive</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the retry writes the text the user still sees",
            )
            assertEquals(
                1,
                events.count { it is NotesUiEvent.NavigateBack },
                "the editor leaves exactly once, after the write that succeeded",
            )
            job.cancel()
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
