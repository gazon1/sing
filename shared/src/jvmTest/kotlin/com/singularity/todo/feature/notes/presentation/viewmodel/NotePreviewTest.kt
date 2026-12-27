
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.feature.notes.presentation.viewmodel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.ids.UserId
import com.singularity.todo.core.linkpreview.FetchKind
import com.singularity.todo.core.linkpreview.FetchedPage
import com.singularity.todo.core.linkpreview.LinkPreviewCache
import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.linkpreview.LinkPreviewRepositoryImpl
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.linkpreview.PageSource
import com.singularity.todo.core.linkpreview.PreviewFetchException
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.Task
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakeNotesRepository
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
@Tag("fast")
class NotePreviewTest {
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
        previews: LinkPreviewRepository? = null,
    ): NotePreview =
        NotePreview(
            repo = notesRepo,
            linkRepo = emptyLinkRepo,
            previews = previews,
            scope = AutoCloseableCoroutineScope(scope.coroutineContext),
        )

    @Test
    fun initial_state_is_Loading() =
        runTest {
            val vm = createVm(scope = this)
            assertIs<NotePreviewState.Loading>(vm.stateFlow.value)
        }

    @Test
    fun loadSetsStateToLoaded() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = this)

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            val state = vm.stateFlow.value
            assertIs<NotePreviewState.Loaded>(state)
            assertEquals(testNote.id, state.note.id)
            assertEquals("Test Note", state.note.title)
        }

    @Test
    fun refreshReloadsCurrentNote() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = this)

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            // Update the note in the store — collect{} sees the new emission
            notesRepo.add(testNote.copy(title = "Updated Title"))

            vm.onIntent(NotePreviewIntent.Refresh)
            advanceTimeBy(1_000)
            runCurrent()

            val state = vm.stateFlow.value
            assertIs<NotePreviewState.Loaded>(state)
            assertEquals("Updated Title", state.note.title)
        }

    @Test
    fun rapid_Load_calls_cancel_previous_job() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = this)

            // Start two loads in rapid succession — second should cancel first
            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            // Should not throw — second load cancelled the first
            assertIs<NotePreviewState.Loaded>(vm.stateFlow.value)
        }

    @Test
    fun deleteFiresSoftDeleteOnRepository() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(testNote)
            val vm = createVm(notesRepo = notesRepo, scope = this)

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            vm.onIntent(NotePreviewIntent.Delete)
            advanceTimeBy(1_000)
            runCurrent()

            // Note should be soft-deleted (deletedAt set)
            val notes = notesRepo.notes
            assertEquals(1, notes.size)
            assertNotNull(notes.values.first().deletedAt)
        }

    @Test
    fun deleteWhenNotLoadedDoesNothing() =
        runTest {
            val notesRepo = FakeNotesRepository()
            val vm = createVm(notesRepo = notesRepo, scope = this)

            vm.onIntent(NotePreviewIntent.Delete)
            advanceTimeBy(1_000)
            runCurrent()

            // No error, state unchanged
            assertIs<NotePreviewState.Loading>(vm.stateFlow.value)
        }

    // ─── The preview of the note's first external link ───────────────────────
    //
    // These tests build the ViewModel with `backgroundScope`: the slot's collector
    // follows the note for as long as the ViewModel lives, so it must not be a child
    // of the test scope — that would never let the test finish.

    /** A page source that answers from a map, and can hold a fetch open. */
    private class FakeSource(private val pages: Map<String, String> = emptyMap()) : PageSource {
        val requested = mutableListOf<String>()

        /** When an address has one here, its fetch waits for it. */
        val holds = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun fetch(
            url: String,
            maxBytes: Int,
            kind: FetchKind,
        ): FetchedPage {
            requested += url
            holds[url]?.await()
            val html = pages[url] ?: throw PreviewFetchException("no page at $url")
            return FetchedPage(finalUrl = url, bytes = html.encodeToByteArray(), contentType = "text/html")
        }
    }

    /** A preferences store in memory, for the preview cache. */
    private class MemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())

        override val data = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private fun repository(
        source: PageSource,
        enabled: Flow<Boolean> = MutableStateFlow(true),
    ): LinkPreviewRepository {
        val clock = FakeClock()
        return LinkPreviewRepositoryImpl(
            source = source,
            cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock),
            linkPreviewsEnabled = enabled,
            clock = clock,
            dispatcher = Dispatchers.Unconfined,
        )
    }

    private fun noteWith(bodyHtml: String) = testNote.copy(bodyHtml = bodyHtml)

    private fun bodyWith(url: String) = "<p><a href=\"$url\">a link</a></p>"

    @Test
    fun `a note with an external link shows a preview`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            val source = FakeSource(mapOf(URL_A to "<meta property=\"og:title\" content=\"A page\">"))
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            val preview = vm.linkPreview.value
            assertIs<LinkPreviewState.Ready>(preview)
            assertEquals(URL_A, preview.preview.url)
        }

    @Test
    fun `a note with only internal links shows no preview`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith("<p><a href=\"note://abc\">a note</a></p>"))
            val source = FakeSource()
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(LinkPreviewState.None, vm.linkPreview.value)
            assertTrue(source.requested.isEmpty(), "an internal link is not a page to fetch")
        }

    @Test
    fun `the shared setting turned off clears the card`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            val source = FakeSource(mapOf(URL_A to "<meta property=\"og:title\" content=\"A page\">"))
            val enabled = MutableStateFlow(true)
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source, enabled))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()
            assertIs<LinkPreviewState.Ready>(vm.linkPreview.value)

            enabled.value = false
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(LinkPreviewState.None, vm.linkPreview.value)
        }

    @Test
    fun `a body with another link moves the card`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            val source =
                FakeSource(
                    mapOf(
                        URL_A to "<meta property=\"og:title\" content=\"A page\">",
                        URL_B to "<meta property=\"og:title\" content=\"Another page\">",
                    ),
                )
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            // The note was edited: its body now names another page.
            notesRepo.add(noteWith(bodyWith(URL_B)))
            vm.onIntent(NotePreviewIntent.Refresh)
            advanceTimeBy(1_000)
            runCurrent()

            val preview = vm.linkPreview.value
            assertIs<LinkPreviewState.Ready>(preview)
            assertEquals(URL_B, preview.preview.url)
        }

    @Test
    fun `a late answer for the previous body is not shown`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            val source = FakeSource(mapOf(URL_A to "<meta property=\"og:title\" content=\"A page\">"))
            val gate = CompletableDeferred<Unit>()
            source.holds[URL_A] = gate
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            // The body changes while the page is still in flight.
            notesRepo.add(noteWith(bodyWith(URL_B)))
            vm.onIntent(NotePreviewIntent.Refresh)
            advanceTimeBy(1_000)
            runCurrent()

            // Now the page for the *old* body lands.
            gate.complete(Unit)
            advanceTimeBy(1_000)
            runCurrent()

            val preview = vm.linkPreview.value
            assertTrue(
                preview !is LinkPreviewState.Ready || preview.preview.url != URL_A,
                "a card for the body that was replaced must not be shown",
            )
            assertIs<NotePreviewState.Loaded>(vm.stateFlow.value)
        }

    @Test
    fun `a failed fetch leaves the note intact`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            // No page to answer: the fetch fails.
            val source = FakeSource()
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()

            val state = vm.stateFlow.value
            assertIs<NotePreviewState.Loaded>(state)
            assertEquals(testNote.id, state.note.id)
            // No page, so no card with a page in it — and the note is still there.
            assertTrue(vm.linkPreview.value !is LinkPreviewState.Ready)
        }

    @Test
    fun `hiding the card dismisses the address`() =
        runTest {
            val notesRepo = FakeNotesRepository()
            notesRepo.seed(noteWith(bodyWith(URL_A)))
            val source = FakeSource(mapOf(URL_A to "<meta property=\"og:title\" content=\"A page\">"))
            val vm = createVm(notesRepo = notesRepo, scope = backgroundScope, previews = repository(source))

            vm.onIntent(NotePreviewIntent.Load(testNote.id.value))
            advanceTimeBy(1_000)
            runCurrent()
            assertIs<LinkPreviewState.Ready>(vm.linkPreview.value)

            vm.onIntent(NotePreviewIntent.HideLinkPreview)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(LinkPreviewState.Hidden, vm.linkPreview.value)
        }

    private companion object {
        const val URL_A = "https://example.com/a"
        const val URL_B = "https://example.com/b"
    }
}
