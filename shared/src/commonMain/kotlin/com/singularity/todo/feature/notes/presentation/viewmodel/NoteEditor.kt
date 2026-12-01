package com.singularity.todo.feature.notes.presentation.viewmodel

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import com.singularity.todo.core.search.SearchMode
import com.singularity.todo.core.text.Revisioned
import com.singularity.todo.core.ui.DraftMviViewModel
import com.singularity.todo.core.ui.DraftUiState
import com.singularity.todo.core.ui.rich.LinkKind
import com.singularity.todo.core.ui.rich.LinkResult
import com.singularity.todo.feature.notes.EditorState.Editing
import com.singularity.todo.feature.notes.ExtractActionsResult
import com.singularity.todo.feature.notes.Note
import com.singularity.todo.feature.notes.NoteAiAction
import com.singularity.todo.feature.notes.NoteAiResult
import com.singularity.todo.feature.notes.NoteAiResult.Improved
import com.singularity.todo.feature.notes.NoteId
import com.singularity.todo.feature.notes.NotesUiEvent
import com.singularity.todo.feature.notes.SuggestTagsResult
import com.singularity.todo.feature.notes.SummarizeResult
import com.singularity.todo.feature.notes.domain.NoteContentMapper
import com.singularity.todo.feature.notes.domain.editor.NoteAiController
import com.singularity.todo.feature.notes.domain.port.NotesRepository
import com.singularity.todo.feature.notes.formatExtractActionsResult
import com.singularity.todo.feature.notes.formatNoteAiResult
import com.singularity.todo.feature.notes.formatSuggestTagsResult
import com.singularity.todo.feature.notes.formatSummarizeResult
import com.singularity.todo.feature.notes.presentation.viewmodel.NotesEditorIntent
import com.singularity.todo.feature.profile.ProfileAwareCurrentUser
import com.singularity.todo.feature.proposals.domain.logic.ProposalFingerprint
import com.singularity.todo.feature.proposals.domain.model.AiProposal
import com.singularity.todo.feature.proposals.domain.model.NoteValue
import com.singularity.todo.feature.proposals.domain.model.ProposalItem
import com.singularity.todo.feature.proposals.domain.model.ProposalItemKind
import com.singularity.todo.feature.proposals.domain.model.ProposalSource
import com.singularity.todo.feature.proposals.domain.port.ProposalRepository
import com.singularity.todo.feature.search.domain.port.InternalLinkRepository
import com.singularity.todo.feature.tasks.domain.model.TaskId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock

/**
 * Note editor ViewModel backed by [DraftMviViewModel].
 *
 * Draft type is [Editing] — the editing session including title, body HTML, and
 * isDirty/isNew flags.
 *
 * Writes go through one writer — [writeNote] — used by both the debounced autosave and
 * the explicit Save. A note is *created* once, with the whole row (including the task
 * attachment, when the note was opened from a task's logbook), and every later save is a
 * targeted UPDATE that touches the content columns only. That is what keeps an attached
 * note in its task's logbook: a content save cannot drop the attachment.
 *
 * Restore returns null since notes are opened by ID, not from draft store.
 *
 * @param repo Note persistence.
 * @param linkRepo For internal link search.
 * @param idGen For generating note IDs on create.
 * @param ai AI improve / action controller.
 * @param log Logger.
 * @param scope Coroutine scope (lifecycle-owned).
 */
internal class NoteEditor(
    private val repo: NotesRepository,
    private val linkRepo: InternalLinkRepository,
    private val idGen: IdGenerator,
    private val ai: NoteAiController,
    private val proposals: ProposalRepository,
    private val log: Logger,
    private val currentUser: ProfileAwareCurrentUser,
    // Stamps the `modified` field of an AI proposal. Read from the system clock it
    // was a value no test could choose, and a proposal's timestamp is exactly the
    // kind of thing a test wants to assert (#91).
    private val clock: Clock,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    // Derived from crashReporter rather than a bare factory call: a coroutine launched on
    // this scope whose body throws with no handler escalates to the platform's
    // uncaught-exception handler — on Android, process death.
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
    // Constructor PARAMETER (not body property) so the autosave lambda can capture it.
    // The default is evaluated before the supercall; the lambda body is NOT executed then.
    autosaveCtx: AutosaveContext = AutosaveContext(repo, currentUser, log),
) : DraftMviViewModel<Editing, NotesEditorIntent, NotesUiEvent>(
        crashReporter = crashReporter,
        initialDraft =
            Editing(
                id = "",
                title = Revisioned.initial(""),
                html = Revisioned.initial(""),
                isDirty = false,
                isNew = true,
            ),
        // The lambda body is stored (not executed) during default parameter evaluation.
        // It captures autosaveCtx from the constructor parameter scope — no 'this' access.
        autosave = { draft ->
            // An untouched draft is not a note yet. Writing it here would leave an
            // empty row behind for a user who opened the editor and left — the same
            // kind of leftover the task logbook used to collect.
            if (draft.isNew && !draft.isDirty) {
                Unit
            } else {
                // The write completes before the lambda returns, so the base class
                // learns the outcome: a failed autosave reaches the user instead of
                // the log.
                when (val outcome = autosaveCtx.writeNote(draft)) {
                    is Either.Left -> throw outcome.error
                    is Either.Right -> Unit
                }
            }
        },
        restore = { null },
        logger = log,
        autosaveDebounceMs = 500L,
        scope = scope,
    ) {
    // Capture the parameter as a property for use by createNoteForTask.
    private val autosaveCtx: AutosaveContext = autosaveCtx

    /**
     * All dependencies required by the autosave lambda.
     * [internal] — not part of the public API but accessible within the same package.
     */
    internal data class AutosaveContext(
        val repo: NotesRepository,
        val currentUser: ProfileAwareCurrentUser,
        val log: Logger,
    ) {
        /**
         * The ids of the notes this writer created in the store.
         *
         * The fact belongs to the writer, not to the draft. The draft's `isNew` flag
         * is cleared by the *save hook*, which runs after the write gave the lock
         * back — so a write that queued behind that save read a draft that still
         * said "new" and created the note a second time. The writer knows what it
         * created, and the two writers are serialised by the same lock, so the
         * bookkeeping cannot disagree with the store.
         *
         * The bookkeeping is keyed by the note's id, not a single flag: one writer can
         * hold two editing sessions in turn — a new note, then another — and a
         * creation that completes late must mark *its own* note. A single flag would
         * let the first note's late creation mark the second note as created, and the
         * second note would then be written with an UPDATE that finds nothing.
         */
        val createdNoteIds: MutableSet<String> = mutableSetOf()
    }

    /** The writer's dependencies, for the code paths that write outside the autosave lambda. */
    val autosaveContext: AutosaveContext get() = autosaveCtx

    /** Watches the open note for rewrites that come from outside this editor. */
    private val rewriteWatcher = NoteRewriteWatcher(repo, vmScope)

    /** True when openEditor could not find the note; blocks autosave. */
    private var _noteNotFound: Boolean = false

    /** Exposed for the screen to render an empty state. */
    val noteNotFound: Boolean get() = _noteNotFound

    /** Opens an existing note for editing. */
    fun openEditor(noteId: String) {
        _noteNotFound = false
        vmScope.launch {
            val note = repo.get(NoteId.fromString(noteId))
            if (note == null) {
                _noteNotFound = true
                emit(NotesUiEvent.Error("Note not found"))
                return@launch
            }
            val html =
                note.bodyHtml
                    ?: note.bodyMarkdown?.let { NoteContentMapper.toHtml(it) }
                    ?: ""
            // Named `opened`, not `draft`: a local named `draft` would shadow the
            // ViewModel's live draft inside the watcher's lambdas, and the
            // watcher must see the *live* draft — otherwise it compares the note
            // against the snapshot it was opened with and reports rewrites for
            // content the user has since changed.
            val opened =
                Editing(
                    id = note.id.value,
                    title = Revisioned.initial(note.title),
                    html = Revisioned.initial(html),
                    isDirty = false,
                    isNew = false,
                )
            // open() FIRST: it advances baseline to the opened note. Calling
            // updateDraft first would make open() a no-op (sameEntity early-return),
            // leaving baseline at the empty initial draft — closeEditor (discard)
            // would then revert to an empty editor instead of the opened note.
            //
            // The note exists: the draft says so (`isNew = false`), so the writer
            // updates it and never creates it.
            open(opened)
            updateDraft { opened }
            rewriteWatcher.start(NoteId.fromString(noteId), { draft }) { note, html ->
                val reseeded =
                    draft.copy(
                        // Each field's count moves for its own field. A rewrite that changed
                        // only the body must not announce itself through the title's count:
                        // the title was not replaced, and the editor's title field must not
                        // be told that it was.
                        title = draft.title.replacedIfChangedBy(note.title),
                        html = draft.html.replacedIfChangedBy(html),
                        isDirty = false,
                        isNew = false,
                    )
                open(reseeded)
                updateDraft { reseeded }
            }
        }
    }

    /**
     * Creates a new note and returns the generated ID.
     *
     * Nothing is written yet: the note reaches the database with the first save, which
     * writes it whole — with the id generated here, so the draft, the navigation and the
     * written row all speak about the same note.
     */
    fun createNote(): String {
        _noteNotFound = false
        // A new note, a new id: the writer has created nothing for it yet, and the
        // id says which creation the writer is talking about.
        val id = NoteId.fromString(idGen.next())
        val draft =
            Editing(
                id = id.value,
                title = Revisioned.initial(""),
                html = Revisioned.initial(""),
                isDirty = false,
                isNew = true,
            )
        open(draft)
        updateDraft { draft }
        return id.value
    }

    /**
     * Opens an empty note that belongs to [taskId].
     *
     * Nothing is written yet — the note is created, already attached, by the first save.
     * The attachment lives in the draft until then, which is what makes the note show up
     * in that task's logbook.
     */
    fun createNoteForTask(taskId: TaskId) {
        createNote()
        updateDraft { it.copy(taskId = taskId) }
    }

    /** Current editor state for the screen. */
    val editorState: DraftUiState<Editing>
        get() = currentState

    override fun validate(draft: Editing): String? = null

    override suspend fun onSaved(saved: Editing): Editing? {
        // Explicit save: the text is stored, so the draft is no longer dirty and no
        // longer "new" — subsequent saves go through update. The dirty flag has to
        // go here too: only the autosave used to clear it (onAutosaved), so a
        // close right after an explicit Save still saw a dirty draft for text that
        // was already on disk.
        //
        // The two flags answer different questions, and only one of them depends on
        // content:
        //
        // - **`isNew` means the note does not exist yet.** The write just created it, so
        //   this is false unconditionally. Guarding it on equality would leave a keystroke
        //   during the save looking like an unsaved new note, and the next save would
        //   CREATE the note a second time — `writeNote` keys on exactly this flag.
        // - **`isDirty` means the text on screen differs from what is stored.** Only true
        //   when the live draft is still the one that was written: the editor stays
        //   editable while `persist()` suspends, and the closing write reads *this*
        //   field, so clearing it for later text would leave the note without the
        //   keystrokes.
        //
        // The flags are cleared for the note the write was about. The live draft may be
        // another note — the editor can start a second note while the first is still
        // being written — and this save says nothing about it: clearing *its* `isNew`
        // would tell the writer that a note it never created exists.
        //
        // The returned value is computed from [saved] for the same reason — the base
        // checkpoints it, and the live draft is not what the save wrote.
        val adjusted = saved.copy(isDirty = false, isNew = false)
        val unchangedSinceWrite = draft == saved
        updateDraft {
            if (it.id != saved.id) {
                it
            } else {
                it.copy(isDirty = if (unchangedSinceWrite) false else it.isDirty, isNew = false)
            }
        }
        emit(NotesUiEvent.SavedPulse)
        return adjusted
    }

    override suspend fun persist(draft: Editing): Either<AppError, Unit> =
        if (_noteNotFound) Either.Right(Unit) else autosaveContext.writeNote(draft)

    override fun onAutosaveError(e: Throwable) {
        log.e(e) { "autosave failed: ${e.message}" }
        vmScope.launch {
            emit(
                NotesUiEvent.SaveFailed(
                    e.message
                        ?: "Autosave failed",
                ),
            )
        }
    }

    override fun onAutosaved(current: Editing) {
        // Nothing was written — the draft was untouched, so it stays "new" and keeps its
        // task attachment until the user writes something or saves.
        if (current.isNew && !current.isDirty) return
        // The autosaved content is persisted: clear the draft-local dirty flag
        // (mirroring the derived DraftUiState.isDirty which the base clears via
        // baseline) and the isNew flag — the note now exists in the repo, so a
        // subsequent save is an update, not a create.
        //
        // `isNew` is false unconditionally, for the reason [onSaved] documents: the note
        // exists now, and a keystroke during the write must not make the next save create
        // it again. `isDirty` only when the live draft is still the one that was written.
        //
        // Both flags are cleared for the note the write was about. The live draft may be
        // another note, and this write says nothing about it.
        val unchangedSinceWrite = draft == current
        updateDraft {
            if (it.id != current.id) {
                it
            } else {
                it.copy(isDirty = if (unchangedSinceWrite) false else it.isDirty, isNew = false)
            }
        }
    }

    override fun onIntent(intent: NotesEditorIntent) {
        when (intent) {
            is NotesEditorIntent.OpenNote -> openEditor(intent.noteId)
            is NotesEditorIntent.CreateNote -> createNote()
            is NotesEditorIntent.EditTitle -> updateDraft { it.withTitle(intent.title) }
            is NotesEditorIntent.EditBody -> updateDraft { it.withBody(intent.html) }
            NotesEditorIntent.SaveNow -> save()
            NotesEditorIntent.Close -> closeEditor()
            is NotesEditorIntent.RunAiAction -> runAiAction(intent.action)
            NotesEditorIntent.DismissError -> dismissError()
        }
    }

    // ─── AI actions via launchDraftEffect ───────────────────────────────────

    private fun runAiAction(action: NoteAiAction) {
        if (!ai.isActionAvailable(action)) return

        // Note-field mutations (Improve, Summarize, Rewrite) and action-extraction go through
        // proposals. SuggestTags is a read-only event (no direct write to the note).
        when (action) {
            NoteAiAction.Improve,
            NoteAiAction.RewriteOneLiner,
            NoteAiAction.RewriteTldr,
            NoteAiAction.RewriteStructured,
            NoteAiAction.Summarize,
            NoteAiAction.ExtractActions,
            -> runAiThroughProposal(action)

            NoteAiAction.SuggestTags,
            -> runAiThroughEvent(action)
        }
    }

    /**
     * AI actions that produce a note-field change or extract tasks: creates a proposal
     * instead of writing directly.
     */
    private fun runAiThroughProposal(action: NoteAiAction) =
        vmScope.launch {
            val current = currentState.draft
            if (current.isNew) return@launch

            val noteId = current.id
            val userId = currentUser.scopedUserId.value
            val now = clock.now()

            // The version the proposal is written against: the note this editor has open
            // may have moved since it was loaded, and a summary that replaces the body is
            // no different from any other body write in what it must not clobber.
            val readAt = repo.get(NoteId.fromString(noteId))?.updatedAt?.toEpochMilliseconds()

            val result = ai.run(action, current.title.value, current.html.value).getOrNull()
            val (kind, summary) =
                when (action) {
                    NoteAiAction.Summarize -> {
                        val summary = (result as? SummarizeResult.Ok)?.summary ?: return@launch
                        val kind =
                            ProposalItemKind.SetNoteField(
                                NoteValue.Summary(summary, expectedUpdatedAt = readAt),
                            )
                        kind to "Summarize: $summary"
                    }

                    NoteAiAction.ExtractActions -> {
                        val actions = (result as? ExtractActionsResult.Ok)?.actions ?: return@launch
                        if (actions.isEmpty()) return@launch
                        val kind = ProposalItemKind.ExtractActions(actions)
                        kind to "Extract ${actions.size} action(s)"
                    }

                    NoteAiAction.Improve -> {
                        val improved = result as? Improved ?: return@launch
                        val kind = ProposalItemKind.SetNoteField(NoteValue.Body(improved.body))
                        kind to formatNoteAiResult(improved)
                    }

                    NoteAiAction.RewriteOneLiner,
                    NoteAiAction.RewriteTldr,
                    NoteAiAction.RewriteStructured,
                    -> {
                        val improved = result as? Improved ?: return@launch
                        val tone =
                            when (action) {
                                NoteAiAction.RewriteOneLiner -> "OneLiner"
                                NoteAiAction.RewriteTldr -> "Tldr"
                                NoteAiAction.RewriteStructured -> "Structured"
                            }
                        val kind = ProposalItemKind.SetNoteField(NoteValue.Body(improved.body))
                        kind to "Rewrite as $tone: ${improved.title}"
                    }

                    else -> {
                        return@launch
                    }
                }

            val item =
                ProposalItem.pending(
                    id =
                        com.singularity.todo.core.ids.ProposalItemId
                            .generate(),
                    proposalId =
                        com.singularity.todo.core.ids.ProposalId
                            .generate(),
                    kind = kind,
                    targetId = noteId,
                    humanSummary = summary,
                    fingerprint = ProposalFingerprint.of(kind, noteId),
                )
            val proposal =
                AiProposal(
                    id = item.proposalId,
                    targetKind = kind.target.targetKind,
                    targetId = noteId,
                    userId = userId,
                    source = ProposalSource.Detail,
                    createdAt = now,
                    updatedAt = now,
                    items = listOf(item),
                )
            proposals.save(proposal).onFailure {
                emit(NotesUiEvent.AiResult("AI error: ${it.message}"))
            }
            // On success, the UI watches proposals and shows the proposal card to the user
        }

    /**
     * AI actions that don't mutate the note directly (read-only): emit through events.
     */
    private fun runAiThroughEvent(action: NoteAiAction) {
        launchDraftEffect(
            key = "ai-$action",
            operation = { current: Editing ->
                ai
                    .run(action, current.title.value, current.html.value)
                    .getOrThrow()
            },
            onResult = { _, _ -> null },
            onEvent = { result ->
                @Suppress("UNCHECKED_CAST")
                when (result) {
                    is SummarizeResult -> NotesUiEvent.AiResult(formatSummarizeResult(result))
                    is ExtractActionsResult -> NotesUiEvent.AiResult(formatExtractActionsResult(result))
                    is SuggestTagsResult -> NotesUiEvent.AiResult(formatSuggestTagsResult(result))
                    is NoteAiResult.Error -> NotesUiEvent.AiResult("AI error: ${result.message}")
                    else -> null
                }
            },
        )
    }

    // ─── Link search ─────────────────────────────────────────────────────

    /**
     * The notes offered for a link, while the person types.
     *
     * The editor states the mode it searches in (F8): the word mode — the
     * suggestion list is asked of the index on every keystroke, and the index
     * answers the beginning of a word (F6).
     */
    suspend fun searchNotesForLink(query: String): List<LinkResult> =
        linkRepo
            .searchNotes(query, LINK_SEARCH_MODE)
            .map { LinkResult(it.id.value, it.title, LinkKind.Note) }

    /** The tasks offered for a link. See [searchNotesForLink]. */
    suspend fun searchTasksForLink(query: String): List<LinkResult> =
        linkRepo
            .searchTasks(query, LINK_SEARCH_MODE)
            .map { LinkResult(it.id.value, it.title, LinkKind.Task) }

    // ─── Closing ─────────────────────────────────────────────────────────

    /**
     * True while the editor's input is closed.
     *
     * The input closes **when the close is requested**, not when the closing write
     * starts: the request is where the wait begins. The screen waits for the
     * proposals' writes to settle before the editor writes, and a keystroke in that
     * window is text no store holds — the title's push lands after the closing write
     * settled, and the writer is sealed by then, so the text is dropped exactly like
     * the one #2724 is about.
     *
     * It is published because the screen closes the editor's input while it is set:
     * the title field, the rich editor and the formatting bar all stop accepting
     * changes.
     */
    private val inputClosed = MutableStateFlow(false)

    /** True while the editor's input is closed: the screen makes the editor read-only. */
    val isInputClosed: StateFlow<Boolean> = inputClosed.asStateFlow()

    /**
     * True while a closing write is in flight.
     *
     * The close is a write, and the write is what decides whether the editor may be
     * left: a second close pressed while the first write is still running must not
     * start a second write — the first one already decided what leaves the screen.
     *
     * It is not the same fact as [inputClosed]: the close is *requested* first and
     * written later, so the input is closed while no write is running yet. A guard
     * that read the input flag would refuse the very write the request asks for.
     */
    private val closing = MutableStateFlow(false)

    /**
     * Closes the editor's input, without writing anything yet.
     *
     * The close has two steps: the **request** and the **write**. The request closes
     * the input, the write stores what was on screen. The screen asks for the
     * request *before* it waits for the writes it has to finish first — the
     * proposals' — so nothing can be typed into an editor that is on its way out.
     *
     * The input opens again when the write fails: the editor stays open then, the
     * user still sees their text, and the next back press is the retry.
     */
    fun requestClose() {
        inputClosed.value = true
    }

    /**
     * Closes the editor by writing what is on screen.
     *
     * The editor autosaves, so the text on screen *is* the note: throwing it away on
     * the way out is what made the back gesture lose a body typed inside the
     * autosave's debounce window (#2724). What the editor holds is written instead.
     *
     * The write happens **before** the editor is left, and the screen leaves only
     * after it succeeded:
     *
     * - A failed write is not a lost text. The editor stays open, the user still
     *   sees what they typed, and the failure is reported — the next back press
     *   writes again. A write on a scope that outlived the screen could only be
     *   logged: the screen was already gone, and the text was already lost.
     * - The write is the same writer the autosave uses, under the same lock — so a
     *   body that is already being written cannot land after this one and overwrite
     *   it. The write closes the writer, so a write that was queued behind it is
     *   refused instead of landing with an older snapshot.
     * - The editor's input is closed **when the close is requested** — the screen
     *   asks for that before it waits for the proposals' writes, so nothing can be
     *   typed into an editor that is on its way out. The write still repeats until
     *   the draft stops changing: that is the safety net for the keystroke that
     *   slipped in before the input closed.
     * - The draft takes no more changes once the write settled: a keystroke after
     *   the settle could not be written (the writer is sealed), and the screen is
     *   on its way out. The keystroke would be lost exactly like the one #2724 is
     *   about, so there is nothing to type.
     */
    fun closeEditor() {
        if (closing.value) return
        _noteNotFound = false
        val current = draft
        if (!current.isDirty) {
            // The note already holds what the editor shows — there is nothing to
            // write, so the editor may leave right away.
            inputClosed.value = true
            closing.value = true
            rewriteWatcher.stop()
            vmScope.launch { emit(NotesUiEvent.NavigateBack) }
            return
        }
        inputClosed.value = true
        closing.value = true
        vmScope.launch {
            // Whether the editor is on its way out. It decides what happens to the
            // `closing` flag below.
            var leaving = false
            try {
                when (val outcome = writeNowAndClose { written, live -> live.sameNoteContentAs(written) }) {
                    is Either.Left -> {
                        log.e(outcome.error.cause) {
                            "the note editor's closing write failed: ${outcome.error.toMessage()}"
                        }
                        // The editor stays open, so the watcher stays too: a note
                        // rewritten from outside must still be noticed.
                        //
                        // The event says *the close* failed, not that a save failed:
                        // the proposal card opens again when the editor stays, and
                        // stays closed while the close runs.
                        emit(NotesUiEvent.CloseFailed(outcome.error.toMessage("Save failed")))
                        return@launch
                    }

                    is Either.Right -> {
                        val written = outcome.value
                        // The note exists now: a write that follows updates it
                        // instead of creating it a second time.
                        updateDraft { it.copy(isNew = false) }
                        // The text is on disk: the note holds what the user typed,
                        // and the flags say so.
                        rewriteWatcher.stop()
                        updateDraft {
                            it.copy(
                                isDirty = if (it.sameNoteContentAs(written)) false else it.isDirty,
                            )
                        }
                        leaving = true
                        emit(NotesUiEvent.NavigateBack)
                        return@launch
                    }
                }
            } finally {
                // The editor that leaves keeps the flag: the navigation event is
                // queued, not delivered, and a second back press in that window must
                // not queue a second navigation — the screen would pop twice. A
                // failed write leaves the editor open, and the next back press is
                // the retry, so the flag goes back — and the input with it, because
                // the editor stays open and the user has to be able to type and
                // retry.
                if (!leaving) {
                    closing.value = false
                    inputClosed.value = false
                }
            }
        }
    }

    private companion object {
        /**
         * The mode the link suggestions are searched in.
         *
         * The editor is a surface, and a surface states the mode it searches in
         * (F8). The word mode is the one it states: the list is asked of the
         * index on every keystroke, and the index answers the beginning of a
         * word (F6).
         */
        val LINK_SEARCH_MODE: SearchMode = SearchMode.Word
    }
}

/**
 * The one writer of the note editor.
 *
 * A note is *created* once — with the whole row, including the task attachment when the
 * note was opened from a task's logbook — and every later save is a targeted UPDATE that
 * touches the content columns only. A content save therefore cannot drop the attachment,
 * which is what keeps an attached note in its task's logbook.
 *
 * The debounced autosave and the explicit Save both come here, so there is one place
 * where "what a save writes" is decided. It is a file-level extension because the
 * autosave lambda is a constructor argument: it cannot reach `this` before the
 * superclass call.
 *
 * The write is **one transaction**: the content and the outgoing links are written by a
 * single repository call. They were two calls, and a failure of the second left the
 * first committed — so a failed write had stored something after all, and the writer's
 * rule that a failed write stored nothing was false. A write queued behind the closing
 * write could then put older text back into the store, over a text that had been
 * committed. One call makes the rule true again: either the note holds the new text and
 * its links, or it holds neither.
 */
internal suspend fun NoteEditor.AutosaveContext.writeNote(draft: Editing): Either<AppError, Unit> {
    val noteId = NoteId.fromString(draft.id)
    // The one writer. A new note is *created* — already attached to its task, if it
    // came from a logbook — and every later save is a targeted UPDATE that touches
    // the content columns only, so it cannot detach the note again.
    //
    // The draft's `isNew` flag alone cannot decide this: it is cleared by the save
    // hook, which runs after the write gave the lock back, so a write that queued
    // behind that save would read a draft that still says "new" and create the note
    // a second time. The writer's own bookkeeping is the truth: it created the note,
    // so it knows — and the bookkeeping is keyed by the note's id, so a creation
    // that completes late marks its own note and not the one being edited now.
    val isCreate = draft.isNew && draft.id !in createdNoteIds
    // The outgoing links are extracted from the rendered HTML and written with the
    // content, in one transaction. This is the write path for the backlinks feature:
    // without it, outgoing_links is never written and [[note://...]] / [[task://...]]
    // links are dead.
    //
    // They are not synced — no DocType describes them, see SyncedWriteEnqueuesTest —
    // so a failure here loses the column locally and there is no later reconciliation
    // that would notice. That is why the write is one transaction and not two: the
    // text and its links are one fact, and half of it is a note with dead backlinks.
    val linkUrls = NoteContentMapper.outgoingLinkUrls(draft.html.value)
    val written =
        if (isCreate) {
            repo.createWithContentAndLinks(
                id = noteId,
                title = draft.title.value,
                bodyMarkdown = "",
                bodyHtml = draft.html.value,
                outgoingLinks = linkUrls,
                taskId = draft.taskId,
            )
        } else {
            repo.updateContentAndLinks(
                id = noteId,
                title = draft.title.value,
                bodyMarkdown = "",
                bodyHtml = draft.html.value,
                outgoingLinks = linkUrls,
            )
        }
    // The repository reports a failure as a failed Result — it does not throw — so
    // the failure becomes a Left here instead of an exception that would be lost.
    // The transaction rolled back, so the store holds nothing of this write: the
    // text the user still sees is still theirs, and the next back press writes it
    // again.
    val writeFailure = written.exceptionOrNull()
    if (writeFailure != null) {
        return Either.Left(AppError.Persistence(writeFailure.toMessage(), code = "notes.editor.persist_failed"))
    }
    // The note exists now. The bookkeeping is set here, under the writer's lock, and
    // not by the save hook: the hook runs later and may be overtaken by the next
    // write. It is keyed by the note's id, so it marks this note and no other.
    if (isCreate) {
        createdNoteIds += draft.id
    }
    return Either.Right(Unit)
}

/**
 * Whether two drafts speak about the same note **and** hold the same content.
 *
 * The identity is part of the answer. Two notes can hold the same text — the user
 * opened a second note with the same title and body while the first one was being
 * written — and a comparison that only looked at the text would call the second note
 * *settled*: the closing write would stop without writing it, and the editor would
 * leave with that note's edits unwritten.
 *
 * The flags are not content: a write clears `isNew` and `isDirty`, so comparing whole
 * drafts would never match the draft that was written, and the caller would read every
 * write as a change.
 */
private fun Editing.sameNoteContentAs(other: Editing): Boolean =
    id == other.id && title.value == other.title.value && html.value == other.html.value
