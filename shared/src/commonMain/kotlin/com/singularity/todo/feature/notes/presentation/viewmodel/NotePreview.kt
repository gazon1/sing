package com.singularity.todo.feature.notes.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.linkpreview.HtmlPreviewUrls
import com.singularity.todo.core.linkpreview.LinkPreviewRepository
import com.singularity.todo.core.linkpreview.LinkPreviewSlot
import com.singularity.todo.core.linkpreview.LinkPreviewState
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviIntent
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Read-only ViewModel for the NotePreview (view) screen.
 *
 * Observes a single note and its backlinks. No editing state lives here —
 * editing is always done through [NoteEditor].
 *
 * The preview of the note's first external link lives here too: the ViewModel owns
 * the address and the fetch, so the screen only draws what it is given.
 */
class NotePreview(
    private val repo: NotesRepository,
    private val linkRepo: InternalLinkRepository,
    /**
     * The preview of the note's first external link.
     *
     * Absent when the graph supplies no repository — a test with no business reading
     * the network builds none, and the screen then shows no card.
     */
    previews: LinkPreviewRepository? = null,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<NotePreviewState, NotePreviewIntent, NotesUiEvent>(
        initialState = NotePreviewState.Loading,
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    private val logger = Logger.withTag("NotePreview")
    private var loadNoteJob: Job? = null

    /**
     * The card under the note body.
     *
     * The address comes from the note's own body — the first external link in it — and
     * the lifecycle around it (the cache read, the fetch, the dismissal, the guard
     * against a late answer) is the shared slot's. What this ViewModel adds is the
     * note's own half: which address the body names, and when it is fetched.
     */
    private val previewSlot =
        previews?.let { repository ->
            LinkPreviewSlot(
                previews = repository,
                scope = vmScope,
                urls = stateFlow.map { state -> state.previewUrl() },
                // The state is the truth about what the body names *now* — the slot's
                // collector sees it a step later.
                currentUrl = { currentState.previewUrl() },
            )
        }

    /** What the card shows: [LinkPreviewState.None] when the note has nothing to preview. */
    val linkPreview: StateFlow<LinkPreviewState> =
        previewSlot?.state ?: MutableStateFlow(LinkPreviewState.None)

    override fun onIntent(intent: NotePreviewIntent) {
        when (intent) {
            is NotePreviewIntent.Load -> loadNote(intent.noteId)
            NotePreviewIntent.Refresh -> refresh()
            NotePreviewIntent.Delete -> delete()
            NotePreviewIntent.HideLinkPreview -> previewSlot?.hide()
        }
    }

    private fun refresh() {
        val currentId = (currentState as? NotePreviewState.Loaded)?.note?.id ?: return
        loadNote(currentId.value)
    }

    private fun loadNote(noteId: String) {
        loadNoteJob?.cancel()
        loadNoteJob =
            vmScope.launch {
                val note = repo.get(NoteId.fromString(noteId))
                if (note == null) {
                    updateState { NotePreviewState.NotFound }
                    return@launch
                }
                val backlinks =
                    try {
                        linkRepo.getBacklinkNotes(noteId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.w(e) { "Failed to load backlink notes" }
                        emptyList()
                    }
                updateState { NotePreviewState.Loaded(note = note, backlinks = backlinks.toImmutableList()) }
                // The card follows the note: the page for its first external link is
                // fetched here, so a composable never starts a request of its own.
                currentState.previewUrl()?.let { url -> previewSlot?.refresh(url) }
            }
    }

    private fun delete() {
        val current = currentState as? NotePreviewState.Loaded ?: return
        emitError("Delete failed", { msg -> NotesUiEvent.Error("Delete failed: $msg") }) {
            repo.delete(current.note.id)
        }
    }
}

sealed interface NotePreviewState {
    data object Loading : NotePreviewState

    data object NotFound : NotePreviewState

    data class Loaded(val note: Note, val backlinks: ImmutableList<Note>) : NotePreviewState {
        val backlinkCount: Int get() = backlinks.size
    }
}

/** One-shot intents for [NotePreview]. */
sealed interface NotePreviewIntent : MviIntent {
    data class Load(val noteId: String) : NotePreviewIntent

    data object Refresh : NotePreviewIntent

    data object Delete : NotePreviewIntent

    /** Dismisses the preview card; the note's own links are untouched. */
    data object HideLinkPreview : NotePreviewIntent
}

/**
 * The first external address in the loaded note's body, or null when it has none.
 *
 * A note that names no address has no card, and one that names only internal
 * addresses has none either — an internal link points inside the app, and there is
 * no page to fetch for it.
 */
private fun NotePreviewState.previewUrl(): String? =
    (this as? NotePreviewState.Loaded)?.note?.bodyHtml?.let { HtmlPreviewUrls.firstExternal(it) }
