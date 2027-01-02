package com.singularity.todo.feature.notes.presentation.viewmodel

import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.coroutines.ReloadTrigger
import com.singularity.todo.core.coroutines.reloadOn
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.files.SharePort
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.platform.todayFlow
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.text.FieldOwnedText
import com.singularity.todo.core.ui.AppMviDiagnostics
import com.singularity.todo.core.ui.MviViewModel
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteFilter
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NoteSortOrder
import com.singularity.todo.feature.notes.NotesListState
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.NotesUiState
import com.singularity.todo.feature.notes.domain.logic.NoteShareText
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.notes.presentation.NotesIntent
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/**
 * Notes list screen ViewModel.
 *
 * Owns: note list filtered by [NoteFilter] and [searchQueryFlow], sorted by [NoteSortOrder].
 * Triggers: filter/sort/search changes, note create/delete/archive/restore.
 * One-shot events: [NotesUiEvent.NavigateToEditor], [NotesUiEvent.NavigateToPreview],
 *   [NotesUiEvent.ShowError].
 *
 * @see NotesListState
 * @see NotesUiState
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@Suppress("TooManyFunctions") // 17 functions: undo path adds 4 internal helpers
class NotesListViewModel(
    private val repo: NotesRepository,
    /**
     * The platform's share.
     *
     * A platform action, so it is a port and not a use case: there is no domain
     * decision to make, and the notes list only hands the text over and reports
     * what came back.
     */
    private val sharePort: SharePort,
    // `todayFlow` requires both now (#91). Defaulted rather than required: daily
    // notes are grouped by the host's day and no test in this tree asserts that
    // grouping, so a required parameter would be a signature change with no failing
    // test behind it. The parameter exists so one can be added.
    private val clock: kotlin.time.Clock = kotlin.time.Clock.System,
    private val timeZone: com.singularity.todo.core.platform.TimeZoneProvider =
        com.singularity.todo.core.platform.systemTimeZone,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    private val scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<NotesUiState, NotesIntent, NotesUiEvent>(
        initialState =
            NotesUiState.Loading(
                filter = NoteFilter.All,
                sortOrder = NoteSortOrder.UpdatedDesc,
                searchQuery = FieldOwnedText.empty(),
            ),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    /**
     * Local reference for use in suspend contexts where the parent class's
     * private `crashReporter` is not accessible.
     */
    private val crashReporter: CrashReportingPort = crashReporter

    private companion object {
        /** Keystrokes settle for this long before a repository query runs. */
        const val SEARCH_DEBOUNCE_MS = 200L

        /**
         * The mode the notes list searches in.
         *
         * The list is a surface, and a surface states the mode it searches in
         * (F8). The word mode is the one it states: the search is asked of the
         * index, and the index answers the beginning of a word (F6).
         */
        val NOTE_SEARCH_MODE: SearchMode = SearchMode.Word

        /** 5-second undo window, matching the snackbar duration. */
        const val UNDO_WINDOW_MS = 5_000L

        private const val DELETE_FAILED = "notes.delete_failed"
        private const val RESTORE_FAILED = "notes.restore_failed"

        /**
         * The observation of the notes list stopped.
         *
         * A fixed label, never the query, the filter or the sort order: the key
         * leaves the device, and the state that carries them is the user's.
         */
        private const val OBSERVE_FAILED = "notes.observe_failed"

        private const val SHARE_FAILED = "notes.share_failed"
    }

    // [filterFlow] and [sortOrderFlow] are inputs to the collector below, not public
    // surface: the state carries both, so the screen reads them from the state instead
    // of collecting a second, independently-timed copy of the same value. Their current
    // values are also what the error path hands back to the screen — the filter chip
    // and the sort menu must not jump back to their defaults because a repository
    // call failed.
    private val filterFlow = MutableStateFlow(NoteFilter.All)

    private val sortOrderFlow = MutableStateFlow(NoteSortOrder.UpdatedDesc)

    /**
     * Raw keystrokes. Debounced before it reaches [filterFlow] so a fast typist
     * triggers one query, not one per character — see [SearchQueryChanged].
     *
     * Its current value is also what the error path hands back to the screen: the raw
     * keystrokes are what the user still sees in the search field, while the applied
     * query lags behind them by the debounce window. Handing back the applied query
     * would wipe the characters the user had typed but the debounce had not yet run.
     *
     * It is a [FieldOwnedText]: every write to it is named, and the only one here is
     * the field's own text coming back.
     */
    private val searchQueryFlow = MutableStateFlow(FieldOwnedText.empty())

    /**
     * The request to observe the notes again after a failure.
     *
     * The failure handling lives inside the attempt it applies to — see
     * [reloadOn] — so a failed load leaves the trigger armed and the Retry
     * intent starts a fresh subscription.
     */
    private val retryTrigger = ReloadTrigger()

    /**
     * The query actually applied to the repository.
     *
     * A blank query passes through with no delay so the first list emission is not
     * held hostage by the debounce — otherwise the screen would sit on `Loading`
     * for 200 ms on every launch. Only real keystrokes wait.
     */
    private val debouncedQueryFlow =
        searchQueryFlow
            .debounce { query -> if (query.text.isEmpty()) 0L else SEARCH_DEBOUNCE_MS }
            .distinctUntilChanged()

    private val _selectedIds = MutableStateFlow<Set<NoteId>>(emptySet())
    private val _isSelectionMode = MutableStateFlow(false)

    /**
     * Tracks a soft-deleted note pending undo, so the snackbar can offer a 5-second window.
     * Null when no delete is pending.
     */
    private val _pendingDelete = MutableStateFlow<PendingDelete?>(null)
    val pendingDelete = _pendingDelete.asStateFlow()

    /** Cooldown job for clearing [_pendingDelete] after the undo window expires. */
    private var pendingDeleteJob: Job? = null

    init {
        scope.launch {
            // Combine five flows: notes + templates + daily notes + sort order + search.
            val templatesFlow = repo.watchTemplates()
            val dailyNotesFlow =
                todayFlow(clock, timeZone.current()).flatMapLatest { today ->
                    val from = today.minus(7, DateTimeUnit.DAY).toString()
                    val to = today.plus(30, DateTimeUnit.DAY).toString()
                    repo.watchDailyNotesInRange(from, to)
                }
            val notesFlow =
                combine(filterFlow, debouncedQueryFlow) { f, query -> f to query }
                    .flatMapLatest { (f, query) ->
                        val flow =
                            when {
                                query.text.isNotBlank() -> repo.search(query.text, NOTE_SEARCH_MODE)
                                f == NoteFilter.All -> repo.observeAll()
                                f == NoteFilter.Pinned -> repo.watchPinned()
                                else -> repo.watchArchived()
                            }
                        flow.map { notes -> Triple(f, query, notes) }
                    }
            // Typed as [NotesUiState]: the error path is a state of its own, and an
            // inferred type of `Content` would make that state a type error.
            val contentFlow: Flow<NotesUiState> =
                combine(notesFlow, templatesFlow, dailyNotesFlow, sortOrderFlow) {
                    (filter, query, allNotes),
                    templates,
                    dailyNotes,
                    sortOrder,
                    ->
                    val sorted = sortNotes(allNotes, sortOrder)
                    val pinned = sorted.filter { it.isPinned }
                    val unpinned = sorted.filter { !it.isPinned }
                    NotesUiState.Content(
                        list =
                            NotesListState(
                                pinned = pinned.toImmutableList(),
                                unpinned = unpinned.toImmutableList(),
                                templates = templates.toImmutableList(),
                                dailyNotes = dailyNotes.toImmutableList(),
                                selectedIds = _selectedIds.value.toImmutableSet(),
                                isSelectionMode = _isSelectionMode.value,
                            ),
                        filter = filter,
                        sortOrder = sortOrder,
                        searchQuery = query,
                    )
                }
            // The failure handling sits inside the attempt it applies to, so a failed
            // load leaves the trigger armed and the Retry intent starts a fresh
            // subscription — see [reloadOn].
            //
            // The failure carries the query, the filter and the sort order. The screen
            // keeps showing the search field and the filter chips while it reports the
            // error, and a state that reset them would clear what the user had chosen
            // — the query in particular, since the field is bound to it and hands an
            // empty string back as if the user had cleared it.
            val listStateFlow: Flow<NotesUiState> =
                reloadOn(
                    trigger = retryTrigger,
                    onFailure = { cause ->
                        // The collection stopped: a defect, not a user-actionable error, so
                        // the cause goes to the reporter as well as to the screen. The
                        // failure crossed a channel hop, and a channel carries a *copy*
                        // of the throwable — the original is its cause, so the copy is
                        // unwrapped before it is reported.
                        val reported = cause.cause ?: cause
                        crashReporter.report(reported, OBSERVE_FAILED)
                        setState(
                            NotesUiState.Error(
                                message = reported.toMessage("Could not load notes"),
                                filter = filterFlow.value,
                                sortOrder = sortOrderFlow.value,
                                searchQuery = searchQueryFlow.value,
                            ),
                        )
                    },
                ) {
                    contentFlow
                }
            listStateFlow.collect { state -> setState(state) }
        }
    }

    private fun sortNotes(
        notes: List<Note>,
        order: NoteSortOrder,
    ): List<Note> =
        when (order) {
            NoteSortOrder.UpdatedDesc -> notes.sortedByDescending { it.updatedAt }
            NoteSortOrder.UpdatedAsc -> notes.sortedBy { it.updatedAt }
            NoteSortOrder.TitleAsc -> notes.sortedBy { it.title.lowercase() }
            NoteSortOrder.TitleDesc -> notes.sortedByDescending { it.title.lowercase() }
        }

    override fun onIntent(intent: NotesIntent) {
        when (intent) {
            is NotesIntent.Delete -> {
                handleDelete(intent.id)
            }

            is NotesIntent.TogglePin -> {
                togglePin(intent.id)
            }

            is NotesIntent.Archive -> {
                archive(intent.id)
            }

            is NotesIntent.Unarchive -> {
                unarchive(intent.id)
            }

            is NotesIntent.SetFilter -> {
                setFilter(intent.filter)
            }

            is NotesIntent.SetSortOrder -> {
                setSortOrder(intent.order)
            }

            is NotesIntent.SearchQueryChanged -> {
                setSearchQuery(intent.query)
            }

            is NotesIntent.EnterSelection -> {
                enterSelectionMode(intent.id)
            }

            is NotesIntent.ToggleSelection -> {
                toggleSelection(intent.id)
            }

            NotesIntent.ExitSelection -> {
                exitSelectionMode()
            }

            NotesIntent.DeleteSelected -> {
                deleteSelected()
            }

            NotesIntent.Retry -> {
                retryTrigger.reload()
            }

            is NotesIntent.CreateNote -> {
                createNoteWithTitle(intent.title)
            }

            is NotesIntent.DeleteNote -> {
                handleDelete(intent.id)
            }

            is NotesIntent.UndoDelete -> {
                scope.launch { handleUndoDeleteTapped() }
            }

            is NotesIntent.Share -> {
                scope.launch { shareNote(intent.id) }
            }
        }
    }

    /**
     * Hands the note's own text to the platform's share.
     *
     * The text is read from the note, not from the row on the screen: the row carries
     * a title and little else, and a share built from it would leave the body behind
     * — the very text the user wrote.
     *
     * What came back is reported as it is. The app knows the platform took the text;
     * it does not know that any receiving app ever delivered it, so it does not say so.
     */
    @Suppress("TooGenericExceptionCaught") // any failure of the repository is a share that did not happen
    private suspend fun shareNote(id: NoteId) {
        val note =
            try {
                repo.get(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                crashReporter.report(failure, SHARE_FAILED)
                emit(NotesUiEvent.Error("Could not share the note"))
                return
            }
        if (note == null) {
            emit(NotesUiEvent.Error("The note is no longer there"))
            return
        }
        val outcome = sharePort.shareText(note.title, NoteShareText.of(note))
        emit(NotesUiEvent.ShareFinished(outcome))
    }

    // ─── Filter / Sort ───────────────────────────────────────────────────────

    /**
     * Records what the user typed in the search field.
     *
     * The field's own text: the field wrote it, and the field already shows it. So it
     * is an echo, and the value is written under that name.
     */
    private fun setSearchQuery(query: String) {
        searchQueryFlow.value = searchQueryFlow.value.echoed(query)
    }

    private fun setFilter(filter: NoteFilter) {
        filterFlow.value = filter
        // The chip is bound to the state, not to the flow: mirror the choice into the
        // state so it holds even when the list collector is not running — after a
        // repository failure, say.
        updateState { current -> current.withFilter(filter) }
    }

    private fun setSortOrder(order: NoteSortOrder) {
        sortOrderFlow.value = order
        // Re-sort current content if already loaded.
        val current = currentState
        if (current is NotesUiState.Content) {
            val sorted = sortNotes(current.list.pinned + current.list.unpinned, order)
            val pinned = sorted.filter { it.isPinned }
            val unpinned = sorted.filter { !it.isPinned }
            setState(
                current.copy(
                    list = current.list.copy(pinned = pinned.toImmutableList(), unpinned = unpinned.toImmutableList()),
                    sortOrder = order,
                ),
            )
        } else {
            // Nothing to re-sort, but the sort menu is bound to the state: the choice
            // must show up in every variant, not only in a loaded list.
            updateState { it.withSortOrder(order) }
        }
    }

    // ─── Pin ───────────────────────────────────────────────────────────────

    private fun togglePin(id: NoteId) {
        val current =
            currentState as? NotesUiState.Content
                ?: return
        val note =
            (current.list.pinned + current.list.unpinned).firstOrNull { it.id == id }
                ?: return
        emitError("Pin failed", { msg -> NotesUiEvent.Error("Pin failed: $msg") }) {
            repo.setPinned(id, !note.isPinned)
        }
    }

    // ─── Archive ───────────────────────────────────────────────────────────

    private fun archive(id: NoteId) {
        emitError("Archive failed", { msg -> NotesUiEvent.Error("Archive failed: $msg") }) {
            repo.archive(id)
        }
    }

    private fun unarchive(id: NoteId) {
        emitError("Unarchive failed", { msg -> NotesUiEvent.Error("Unarchive failed: $msg") }) {
            repo.unarchive(id)
        }
    }

    // ─── Multi-select ──────────────────────────────────────────────────────
    //
    // These write the state directly. They used to write only the two
    // `MutableStateFlow`s and rely on the `combine` in `init` to copy them into
    // `NotesListState` — which it only does when one of the source lists emits.
    // With every list idle a selection never reached the state the screen reads,
    // so the checkboxes stayed unchecked; a test now pins that.

    /** The one place selection is written into the state the screen renders. */
    private fun updateSelection(selected: Set<NoteId>) =
        updateState { current ->
            val content = current as? NotesUiState.Content ?: return@updateState current
            content.copy(
                list =
                    content.list.copy(
                        selectedIds = selected.toImmutableSet(),
                        isSelectionMode = selected.isNotEmpty(),
                    ),
            )
        }

    private fun enterSelectionMode(id: NoteId) {
        _isSelectionMode.value = true
        _selectedIds.value = setOf(id)
        updateSelection(setOf(id))
    }

    private fun exitSelectionMode() {
        _isSelectionMode.value = false
        _selectedIds.value = emptySet()
        updateSelection(emptySet())
    }

    private fun toggleSelection(id: NoteId) {
        val current = _selectedIds.value
        val updated = if (id in current) current - id else current + id
        _selectedIds.value = updated
        if (updated.isEmpty()) {
            _isSelectionMode.value = false
        }
        updateSelection(updated)
    }

    /**
     * Deletes every selected note.
     *
     * Every delete is attempted even if one fails — a bulk operation that stops at the
     * first failure leaves the selection describing a half-applied request — and the
     * first failure is what gets reported. Which one is arbitrary, and saying so is
     * honest: the alternative is to report nothing until every delete had run, and a
     * user watching a selection clear has no way to tell that several notes did not go.
     */
    private fun deleteSelected() {
        val ids = _selectedIds.value.toList()
        emitError("Delete failed", { msg -> NotesUiEvent.Error("Delete failed: $msg") }) {
            val firstFailure = ids.map { id -> repo.delete(id) }.firstOrNull { it.isFailure }
            exitSelectionMode()
            firstFailure ?: Result.success(Unit)
        }
    }

    // ─── Quick-create ──────────────────────────────────────────────────────

    /**
     * Creates a note with the given title, then asks the screen to open it.
     *
     * The navigation carries [NotesUiEvent.NavigateToEditor] with the id the repository
     * returned. This method deliberately does not return an id: the write is launched, so
     * there is nothing to return synchronously, and a locally generated id would name a
     * note that was never created.
     */
    fun createNoteWithTitle(title: String) {
        scope.launch {
            repo
                .createNoteWithTitle(title)
                .onSuccess { emit(NotesUiEvent.NavigateToEditor(it)) }
                .onFailure { emit(NotesUiEvent.Error(it.toMessage("Create note failed"))) }
        }
    }

    // ─── Delete / Undo ──────────────────────────────────────────────────

    /**
     * Soft-deletes a note, then offers [NotesUiEvent.UndoDelete] for as long as
     * [_pendingDelete] holds the entry.
     *
     * ## What this used to do
     *
     * It deferred the write until the undo window expired. So tapping delete left
     * the note sitting in the list for five seconds — the KDoc's claim that "the
     * note disappears from the list optimistically" was false, because
     * [_pendingDelete] is never read when the list state is built — and then the
     * note vanished on its own. Tapping Undo instead called [repo.restore] against
     * a note that had never been deleted, cancelling the job that would have
     * deleted it: a write with no meaning, against a live row.
     *
     * That deferred shape also contradicted `docs/decisions/2026-09-08-task-restore-undo`,
     * which has the delete already performed, and claimed here to match
     * `AgendaViewModel` — which never deleted anything at all. Both have since been
     * fixed; this one is now the behaviour the comment claimed to describe.
     */
    private fun handleDelete(noteId: NoteId) {
        val noteTitle = findNoteTitle(noteId)

        scope.launch {
            val deleted = repo.delete(noteId)
            if (deleted.isFailure) {
                val error = deleted.exceptionOrNull() ?: IllegalStateException("delete failed")
                crashReporter.report(error, DELETE_FAILED)
                emit(NotesUiEvent.Error("Delete failed"))
                return@launch
            }

            // Claimed only now, so a failed delete never evicts a recoverable undo.
            pendingDeleteJob?.cancel()
            _pendingDelete.value = PendingDelete(noteId, noteTitle)
            emit(NotesUiEvent.UndoDelete(noteId, noteTitle))

            pendingDeleteJob =
                scope.launch {
                    delay(UNDO_WINDOW_MS)
                    _pendingDelete.value = null
                }
        }
    }

    /**
     * Restores the note held by [_pendingDelete].
     *
     * The marker is cleared **only on success** and the timer is left running: a
     * failed reversal must leave the offer addressable, because clearing the
     * pending slot before knowing the write worked removes the only recovery path
     * at the moment the user needs it. See `delete-safety-feedback` Phase 1 and #78.
     */
    private suspend fun handleUndoDeleteTapped() {
        val pending = _pendingDelete.value ?: return
        repo
            .restore(pending.noteId)
            .onSuccess {
                pendingDeleteJob?.cancel()
                _pendingDelete.value = null
            }.onFailure {
                crashReporter.report(it, RESTORE_FAILED)
                emit(NotesUiEvent.Error("Could not restore"))
            }
    }

    private fun findNoteTitle(noteId: NoteId): String {
        val current = currentState as? NotesUiState.Content ?: return "Note"
        val note =
            current.list.pinned
                .plus(current.list.unpinned)
                .plus(current.list.templates)
                .plus(current.list.dailyNotes)
                .firstOrNull { it.id == noteId }
        return note?.title?.ifEmpty { "Note" } ?: "Note"
    }
}

/**
 * A note that has been soft-deleted and is pending an undo window.
 *
 * @param noteId The deleted note id.
 * @param title  Short label for the snackbar.
 */
data class PendingDelete(val noteId: NoteId, val title: String)

/**
 * Copies a new filter into every variant of the state.
 *
 * The filter chip is bound to the state, so the choice has to be written into the
 * state itself: a variant that kept the old filter would show a chip that no longer
 * matches what the list is filtered by.
 */
private fun NotesUiState.withFilter(filter: NoteFilter): NotesUiState =
    when (this) {
        is NotesUiState.Content -> copy(filter = filter)
        is NotesUiState.Error -> copy(filter = filter)
        is NotesUiState.Loading -> copy(filter = filter)
    }

/**
 * Copies a new sort order into every variant of the state.
 *
 * @see withFilter
 */
private fun NotesUiState.withSortOrder(order: NoteSortOrder): NotesUiState =
    when (this) {
        is NotesUiState.Content -> copy(sortOrder = order)
        is NotesUiState.Error -> copy(sortOrder = order)
        is NotesUiState.Loading -> copy(sortOrder = order)
    }
