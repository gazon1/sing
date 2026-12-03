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
import com.singularity.todo.test.helpers.VmScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import com.singularity.todo.test.helpers.testVm as harnessTestVm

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
     * The editor in the shape the closing write needs.
     *
     * The harness builds the scope ([VmScope.Background]): the editor's own `Job`
     * hangs off the background scope, so the pop cancels the editor's work and
     * nothing else — the test itself keeps running.
     */
    private fun TestScope.closingEditor(notesRepo: FakeNotesRepository): Pair<NoteEditor, AutoCloseableCoroutineScope> {
        var editorScope: AutoCloseableCoroutineScope? = null
        val editor =
            harnessTestVm(
                stateAccessor = { it.stateFlow },
                vmScope = VmScope.Background,
            ) { harnessScope ->
                editorScope = harnessScope
                createVm(
                    notesRepo = notesRepo,
                    scope = harnessScope,
                    editorScope = harnessScope,
                )
            }.vm
        return editor to requireNotNull(editorScope)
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
            // The editor's own scope comes from the harness: the pop cancels it, and
            // cancelling it must not cancel the test itself.
            val (vm, editorScope) = closingEditor(notesRepo)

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
     * An edit that lands after the closing write settled is not accepted.
     *
     * The screen leaves when the navigation event is delivered, and the event is
     * queued — the editor is still on screen in the window between the settle and the
     * pop. A keystroke there carries text the store cannot hold: the writer is
     * sealed, so no write of it can land. The draft therefore keeps what was
     * written, and so does the note.
     */
    @Test
    fun `an edit after the closing write settled is not accepted`() =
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

            vm.onIntent(NotesEditorIntent.EditBody("<p>Written by the closing write</p>"))
            runCurrent()

            vm.closeEditor()
            runCurrent()

            // The screen has not popped yet: the navigation event is queued, not
            // delivered. The user types in that window.
            vm.onIntent(NotesEditorIntent.EditBody("<p>Typed after the settle</p>"))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(
                "<p>Written by the closing write</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the note holds what the closing write stored",
            )
            val state = vm.stateFlow.value.draft
            assertIs<EditorState.Editing>(state)
            assertEquals(
                "<p>Written by the closing write</p>",
                state.html.value,
                "the draft keeps what was written: it does not describe text no store holds",
            )
            job.cancel()
        }

    /**
     * The editor's input is closed while the editor closes.
     *
     * The closing write is the last write: a keystroke that lands after it settled
     * could not be stored, and the editor is on its way out. The screen therefore
     * makes the editor read-only while the close runs — and a failed write opens it
     * again, because the editor stays open and the user has to be able to type and
     * retry.
     */
    @Test
    fun `the editor closes its input while it closes and opens it again after a failed write`() =
        runTest {
            val notesRepo = ScriptedNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope)

            vm.openEditor(testNote.id.value)
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(NotesEditorIntent.EditBody("<p>Text that must survive</p>"))
            runCurrent()

            // The write waits in the repository, so the close is in flight.
            notesRepo.gate = CompletableDeferred()
            vm.closeEditor()
            runCurrent()
            notesRepo.writeStarted.await()

            assertTrue(vm.isInputClosed.value, "the input is closed while the closing write runs")

            // The write fails: the editor stays open, so the input opens again.
            notesRepo.failNextWrite = true
            notesRepo.gate?.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            assertFalse(vm.isInputClosed.value, "the input opens again when the write failed")
        }

    /**
     * The input closes when the close is **requested**, and the write still follows.
     *
     * The close has two steps: the request and the write. The screen waits for the
     * proposals' writes to settle between them, and a keystroke in that window is
     * text no store holds — the title's push lands after the closing write settled,
     * and the writer is sealed by then, so the text is dropped exactly like the one
     * #2724 is about.
     *
     * So the request closes the input — and the write that follows it is still the
     * write that stores what the editor showed. The two are different facts: the
     * input is closed while no write is running yet.
     */
    @Test
    fun `the input closes when the close is requested and the write still follows`() =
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

            vm.onIntent(NotesEditorIntent.EditBody("<p>Text that must survive</p>"))
            runCurrent()

            // The close is requested: the screen is about to wait for the other
            // writes before the editor writes.
            vm.requestClose()

            assertTrue(vm.isInputClosed.value, "the input closes when the close is requested")
            assertTrue(
                events.none { it is NotesUiEvent.NavigateBack },
                "the request alone does not leave the editor",
            )
            assertEquals(
                "<p>Hello world</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the request alone writes nothing",
            )

            // The write follows.
            vm.closeEditor()
            runCurrent()

            assertEquals(
                "<p>Text that must survive</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the write that follows the request stores what the editor showed",
            )
            assertEquals(
                1,
                events.count { it is NotesUiEvent.NavigateBack },
                "the editor leaves after the write that succeeded",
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
                events.any { it is NotesUiEvent.CloseFailed },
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
     * A closing write that fails stores nothing.
     *
     * The writer's rule is that **a failed write stored nothing**: the seal the
     * closing write puts up is rolled back when the write fails, because the editor
     * stays open and the autosave of the text the user still sees has to be allowed
     * to run. That rule only holds when the write is atomic.
     *
     * The note's text and its outgoing links were two writes, so a failure of the
     * second left the first committed — and a write queued behind the closing write
     * then put an older text over the text the failed write had committed. The write
     * is one transaction now, so a failure stores nothing at all.
     *
     * The scenario is the reviewer's: the closing write runs, the user types while it
     * runs, the autosave of that newer text queues behind it, and the closing
     * write's links fail.
     */
    @Test
    fun `a failed closing write stores nothing and the write behind it keeps the newer text`() =
        runTest {
            val notesRepo = ScriptedNotesRepository()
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

            // The user types; the debounce has not fired yet.
            vm.onIntent(NotesEditorIntent.EditBody("<p>first</p>"))
            runCurrent()

            // The editor closes. The closing write takes the writer's lock and waits
            // in the repository — so the debounce can fire while it runs.
            notesRepo.gate = CompletableDeferred()
            vm.closeEditor()
            runCurrent()
            notesRepo.writeStarted.await()

            // The user types again while the closing write is in flight. The closing
            // write carries the older snapshot; the autosave of the newer text is
            // queued behind it.
            vm.onIntent(NotesEditorIntent.EditBody("<p>second</p>"))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()

            // The closing write fails: its outgoing links cannot be written.
            notesRepo.failNextWrite = true
            notesRepo.gate?.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            assertTrue(
                "<p>first</p>" !in notesRepo.storedBodies,
                "the failed write stored nothing: the text it carried never reached the store",
            )
            assertTrue(
                events.none { it is NotesUiEvent.NavigateBack },
                "the editor must not leave over a write that failed",
            )
            assertTrue(
                events.any { it is NotesUiEvent.CloseFailed },
                "the failed write is reported to the user",
            )

            // The queued autosave ran after the failed closing write: the editor
            // stayed open, so the writer stayed open too, and the text the user
            // still sees reached the store.
            assertEquals(
                "<p>second</p>",
                notesRepo.notes[testNote.id.value]?.bodyHtml,
                "the text the user sees is not lost",
            )
            job.cancel()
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

    override suspend fun updateContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
    ): Result<Unit> {
        writes += title
        writeStarted.complete(Unit)
        gate?.await()
        return super.updateContentAndLinks(
            id = id,
            title = title,
            bodyMarkdown = bodyMarkdown,
            bodyHtml = bodyHtml,
            outgoingLinks = outgoingLinks,
        )
    }
}

/**
 * A notes repository whose writes can be held at a gate and whose outgoing links can
 * fail.
 *
 * It records the texts that reached the store, so a test can tell a write that
 * **stored** something from a write that failed.
 *
 * The two write shapes are both modelled, and they differ in exactly the way the fix
 * is about:
 *
 * - [updateContentAndLinks] is one transaction: the links write failing rolls the
 *   content write back, so nothing lands.
 * - [updateContent] followed by [setOutgoingLinks] is the shape the editor used
 *   before: the content lands, and only then does the links write fail.
 *
 * A test that asserts that a failed write stored nothing therefore fails when the
 * editor goes back to the two-write shape — the fake stores the content first, and
 * the store holds a text the failed write was supposed to leave behind.
 */
private class ScriptedNotesRepository : FakeNotesRepository() {
    /** Holds a write until the test releases it. */
    var gate: CompletableDeferred<Unit>? = null

    /** Completes when a write reaches the repository. */
    val writeStarted = CompletableDeferred<Unit>()

    /** Whether the next write fails on its outgoing links. */
    var failNextWrite: Boolean = false

    /** The texts that reached the store, in the order they arrived. */
    val storedBodies = mutableListOf<String>()

    override suspend fun updateContentAndLinks(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
        outgoingLinks: List<String>,
    ): Result<Unit> {
        writeStarted.complete(Unit)
        gate?.await()
        if (failNextWrite) {
            // The transaction rolls back: the text does not reach the store.
            failNextWrite = false
            return Result.failure(IllegalStateException("links are down"))
        }
        storedBodies += bodyHtml
        return super.updateContentAndLinks(
            id = id,
            title = title,
            bodyMarkdown = bodyMarkdown,
            bodyHtml = bodyHtml,
            outgoingLinks = outgoingLinks,
        )
    }

    override suspend fun updateContent(
        id: NoteId,
        title: String,
        bodyMarkdown: String,
        bodyHtml: String,
    ): Result<Unit> {
        writeStarted.complete(Unit)
        gate?.await()
        storedBodies += bodyHtml
        return super.updateContent(id, title, bodyMarkdown, bodyHtml)
    }

    override suspend fun setOutgoingLinks(
        id: NoteId,
        links: List<String>,
    ): Result<Unit> {
        if (failNextWrite) {
            failNextWrite = false
            return Result.failure(IllegalStateException("links are down"))
        }
        return super.setOutgoingLinks(id, links)
    }
}
