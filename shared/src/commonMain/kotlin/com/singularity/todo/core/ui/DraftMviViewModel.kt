package com.singularity.todo.core.ui

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.Either
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.toMessage
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.observability.NoOpCrashReportingPort
import com.singularity.todo.core.observability.reportingScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * A draft value together with the editing session it belongs to.
 *
 * The session travels with the value because a write carries a *snapshot*, and a
 * snapshot belongs to the session that produced it. The editor can move on to
 * another entity while a write of the previous session is still queued, and such a
 * write has to be recognisable as the previous session's. A session read at write
 * time cannot tell the two apart: by then the editor may already hold another
 * entity, and the queued snapshot would pass for the current session's and land
 * after the closing write.
 *
 * The **revision** travels with it for the same reason, one step finer: the session
 * says *which* editing session produced the snapshot, the revision says *how old* it
 * is. The session cannot answer "is this snapshot older than the one the closing
 * write stored?" — the closing write may have stored a draft of a LATER session
 * (the editor moved on while the write ran), and that later session is not sealed,
 * so a write queued behind the closing write would pass the session check and put
 * the older text back into the store. The revision answers it for every session:
 * a write may land only when it carries a revision the closing write has not
 * stored yet.
 */
private data class Sessioned<D : Any>(val value: D, val session: Int, val revision: Int)

/**
 * MVI base for editor/draft screens. Encapsulates:
 * - A [draft] value (backed by [DraftState]) mutated via [updateDraft]
 * - Debounced silent autosave (no "Saved" event from autosave)
 * - Explicit [save] with validation + [persist] + checkpoint + [onSaved] callback
 * - Entity switching via [open]
 * - Async effects on the draft via [launchDraftEffect]
 *
 * ## Autosave is silent
 * Autosave failures call [onAutosaveError] only — they do NOT emit a "Saved" event,
 * and they do NOT move the [DraftState] checkpoint. Only explicit [save] does both.
 * This prevents the "Saved-spam" regression where every keystroke in a debounce
 * window fires a notification, and keeps [DraftUiState.isDirty] honest.
 *
 * ## Single source of truth for state
 * All of `draft`, `isSaving`, `error`, and `isDirty` live in one [MutableStateFlow]
 * of [DraftUiState], updated atomically via [MutableStateFlow.update]. There is no
 * separate `combine` step re-deriving state from multiple flows — that
 * intermediate design allowed a window where the UI could observe a new draft
 * paired with a stale error flag. Live validation is a pure function of the
 * draft computed inline on every update; [DraftUiState.error] is reserved for
 * persistence-layer failures (autosave/save), which is the only kind of error
 * that needs to survive across an `updateDraft` call.
 *
 * **The draft value is owned by [draftState]; [DraftUiState.draft] is its published
 * snapshot.** Exactly one function writes the snapshot — [pushUiState] — and every
 * mutation ([updateDraft], [open], [discard], restore, [save]) ends with it. The copy
 * is what makes a snapshot atomic for the UI; deriving it from two flows would
 * reintroduce the stale-pairing window above. See
 * `2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md`.
 *
 * ## What a subclass may override
 * Six seams, each with a production consumer: [validate] and [persist] (abstract — the
 * editor's own logic), and [onSaved] / [onAutosaved] / [onAutosaveError] / [clearAutosave]
 * for reporting and storage side effects. The mutation path itself ([updateDraft], [open],
 * [discard], [dismissError], [launchDraftEffect], [save]) is **final**: an overridable
 * writer can skip [pushUiState] and leave the snapshot describing a draft the ViewModel no
 * longer holds — the same bypass that made [save] non-`open`.
 *
 * ## Usage
 * ```
 * class TaskCreateViewModel(
 *     deps: TaskCreateDeps,
 *     initialDueDate: LocalDate?,
 *     scope: AutoCloseableCoroutineScope,
 * ) : DraftMviViewModel<TaskDraft, TaskCreateIntent, TaskCreateUiEvent>(
 *     initialDraft = TaskDraft(dueDate = initialDueDate?.toOption()),
 *     autosave = { draft -> deps.draftStore.save(DRAFT_KEY, draft, TaskDraft.serializer()) },
 *     restore = { deps.draftStore.load(DRAFT_KEY, TaskDraft.serializer()) },
 *     logger = Logger.withTag("TaskCreate"),
 *     scope = scope,
 * ) {
 *     override fun validate(draft: TaskDraft): String? =
 *         if (draft.title.isBlank()) "Title is required" else null
 *
 *     override suspend fun persist(draft: TaskDraft): Either<AppError, Unit> =
 *         deps.createFromDraft(draft)
 *
 *     override suspend fun clearAutosave() {
 *         deps.draftStore.clear(DRAFT_KEY)
 *     }
 *
 *     override suspend fun onSaved(saved: TaskDraft): TaskDraft? {
 *         emit(TaskCreateUiEvent.Saved)
 *         return null
 *     }
 * }
 * ```
 *
 * @param D Draft type (the entity being edited, e.g. [TaskDraft]).
 * @param I Intent type extending [MviIntent].
 * @param E Event type extending [MviEvent].
 * @param initialDraft The starting draft when the editor opens fresh (no restore).
 * @param autosave Called after each debounce window with the current draft.
 *   Must be idempotent — calling it multiple times with the same draft is safe.
 *   Called silently; failures go to [onAutosaveError] only; never moves the checkpoint.
 * @param restore Called once on init, *before* the autosave loop starts, to restore
 *   a previously saved draft. Return null if no draft was saved — [initialDraft] is used.
 *   Running this to completion before autosave starts (rather than racing the two
 *   in parallel) means a slow restore can no longer lose to the user's first
 *   keystroke: there is no window where typing beats restore and silently
 *   discards it.
 * @param logger For [onAutosaveError] logging.
 * @param autosaveDebounceMs Milliseconds to wait after the last edit before autosaving.
 * @param scope Coroutine scope for collectors and async work.
 */
@OptIn(FlowPreview::class)
@Suppress("TooManyFunctions") // 22 functions: the write a navigation owes (writeNowAndClose)
// and its seal added three; the autosave of one draft is a function of its own (autosaveOnce)
abstract class DraftMviViewModel<D : Any, I : MviIntent, E : MviEvent>(
    private val initialDraft: D,
    private val autosave: suspend (D) -> Unit,
    private val restore: suspend () -> D? = { null },
    private val logger: Logger,
    private val autosaveDebounceMs: Long = 500L,
    private val crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<DraftUiState<D>, I, E>(
        initialState = DraftUiState(draft = initialDraft),
        diagnostics = AppMviDiagnostics(crashReporter),
        scope = scope,
    ) {
    private val draftState =
        DraftState(
            initial = Sessioned(initialDraft, 0, 0),
            sameContent = { a, b -> a.value == b.value },
        )

    /**
     * In-flight draft effects, keyed by the [launchDraftEffect] key that started them.
     *
     * A plain map because this is touched only from [launchDraftEffect], which the UI
     * calls on the main thread and which reads, replaces and cancels synchronously
     * before returning — the coroutines it stores are *launched* elsewhere, but the
     * map is not shared with them. `ConcurrentHashMap` said otherwise, and said it
     * about a class that does not exist on Kotlin/Native.
     */
    private val effectJobs = mutableMapOf<Any, Job>()

    /**
     * Serialises the two writers: the debounced autosave and the explicit [save].
     *
     * They write the same entity, and they are started independently — the editor stays
     * editable while a save suspends, and the debounce fires on its own schedule. Without
     * this, a save that captured draft A can still be in flight when the autosave writes
     * the newer B, and A then lands on top of B: the store keeps the *older* text, the
     * user sees the newer text on screen and reads "dirty", and a process death loses it.
     *
     * The lock is what makes the later write the last write. It does not make a write
     * cancellable — see [save] on what is still not cancelled.
     */
    private val writeLock = Mutex()

    private companion object {
        /** No writer was closed yet. */
        const val NO_SESSION: Int = -1

        /** No closing write stored a draft yet. */
        const val NO_REVISION: Int = -1
    }

    /**
     * Draft values whose stored copies are being cleared, or were cleared while an autosave
     * emission for them was still pending/in-flight. A write the debounce still holds for one
     * of them lands *after* the clear and puts the draft back (#3256). Ordering is not
     * cancellation — [writeLock] makes the two writes take turns, it does not cancel one.
     *
     * A set, not a single slot: several clears can be in flight at once, and overwriting one
     * marker with another would make a failure from the earlier cleared draft user-visible
     * again (#3258 review). Markers are consumed by the autosave collector when it skips,
     * successfully writes, or suppresses a failure for that draft value — so a draft value
     * edited back after a clear can be autosaved normally (#3258 Role B review). Unconsumed
     * markers for values never emitted again are bounded per editor lifetime and cleared on
     * [open], except markers protected by [pendingFailureCheckDrafts].
     *
     * Guarded by [writeLock].
     */
    private val clearingDrafts = mutableSetOf<D>()

    /**
     * Draft values whose autosave write failed and whose obsolete-failure check is still
     * pending in the collector. The check must be a separate FIFO [writeLock] acquisition so
     * a [forgetPendingAutosave] already queued can add its marker first (#3258); this set
     * keeps [open] from clearing that marker in the window between failure and check.
     *
     * Guarded by [writeLock].
     */
    private val pendingFailureCheckDrafts = mutableSetOf<D>()

    /**
     * The editing session the writer belongs to.
     *
     * [open] starts a new one: the drafts of two sessions are two editing sessions, and
     * a write that belongs to the previous one must not be counted for this one. The
     * number is what a write remembers when it captures its snapshot, and what it
     * compares against under the lock.
     *
     * Volatile because [open] runs on the caller's thread while the writers read it on
     * the VM's.
     */
    @Volatile
    private var writerSession: Int = 0

    /**
     * The revision of the current draft: a counter that grows with every **change** of
     * the draft's content.
     *
     * The session says which editing session a snapshot belongs to; the revision says
     * how old it is. The revision is what lets the writer refuse a snapshot that is not
     * newer than the one the closing write stored — see [closedRevision].
     *
     * It only grows when the content changes: an edit that changes nothing keeps the
     * revision, so the draft flow does not emit and no write is scheduled for it.
     */
    @Volatile
    private var draftRevision: Int = 0

    /**
     * The newest session whose writer a closing write closed, or [NO_SESSION] while no
     * writer was closed.
     *
     * A write that is queued behind the closing write — an autosave the debounce had
     * already emitted, or an explicit save that captured its draft before the close —
     * carries an **older** snapshot. Writing it after the close would put the older
     * text back into the store, and the editor is gone: nobody would see it happen.
     *
     * It is set when the close is **requested** and read inside the lock hold of every
     * write. A write that is already running lands *before* the closing write —
     * [writeLock] makes them take turns — and a write that starts afterwards sees the
     * seal and refuses. That is the whole guarantee, and it does not depend on the
     * order in which the queued writers asked for the lock.
     *
     * A **session number** and not a flag, because one ViewModel outlives one editing
     * session: the note editor's route reuses a single ViewModel for every *new* note.
     * A flag that [open] cleared would be cleared while a write of the closed session
     * was still queued, and that write would land with its older snapshot — the very
     * defect the seal exists to prevent. The number keeps the seal attached to the
     * session it closed.
     */
    @Volatile
    private var closedWriterSession: Int = NO_SESSION

    /**
     * The newest revision a closing write has stored, or [NO_REVISION] while no
     * closing write has stored anything.
     *
     * The session seal above answers "may this write land?" for the session the
     * closing write was requested for. It cannot answer it for a **later** session:
     * the editor can move on to another entity while the closing write runs, the
     * closing write stores the live draft — which then belongs to that later
     * session — and the later session is not sealed. A write that was queued behind
     * the closing write and carries an OLDER snapshot of that draft would pass the
     * session check and put the older text back into the store.
     *
     * The revision answers exactly that: the number grows with every change of the
     * draft, so a snapshot that is not newer than the one the closing write stored
     * is refused, whatever session it belongs to. A snapshot that IS newer still
     * lands — it carries text the closing write never stored.
     */
    @Volatile
    private var closedRevision: Int = NO_REVISION

    /**
     * The newest session whose closing write **settled**: the write stored the draft and
     * found it unchanged, so the store holds what the editor showed.
     *
     * A settled writer is closed for *editing* as well as for writing. The screen leaves
     * right after the settle, but the navigation event is queued, not delivered — the
     * editor is still on screen until it is. A keystroke in that window would carry a
     * revision the seal refuses to write: the session is closed, so no write of it can
     * land ([mayWrite]). Accepting the edit would leave the draft describing text that
     * no store holds — the very defect #2724 is about, in a smaller window.
     *
     * So the draft stops accepting changes once its writer settled: the editor shows what
     * was written, and the store holds it. The screen closes the editor's input while the
     * close runs, so the user cannot type into an editor that is on its way out.
     *
     * It is set when the write settles and not when the close is requested: an edit that
     * lands *while* the closing write runs is text the write has to store — the write
     * repeats until the draft stops changing — and refusing it would lose it.
     */
    @Volatile
    private var settledWriterSession: Int = NO_SESSION

    /**
     * Whether the draft's writer settled — the closing write stored it and the screen is
     * about to leave.
     */
    private fun isWriterSettled(): Boolean = writerSession <= settledWriterSession

    /**
     * Whether a write that captured [session] may still land.
     *
     * It may not when the session it captured is not newer than the newest closed one:
     * the closing write already stored that session's draft, and a write that lands
     * after it would put an older text back into the store.
     *
     * A session that was never closed is not affected: the editor may have moved on to
     * another entity without closing this one, and that session's write still has to
     * reach the store.
     */
    private fun isClosed(session: Int): Boolean = session <= closedWriterSession

    /**
     * Whether a write that captured [session] and [revision] may still land.
     *
     * Two seals, and both have to agree:
     * - the **session** seal: the closing write already stored that session's draft,
     *   and a write that lands after it would put an older text back into the store;
     * - the **revision** seal: the closing write stored a draft, and a write that
     *   carries a snapshot that is not newer than it would put an older text back —
     *   whichever session that snapshot belongs to.
     *
     * A session that was never closed and a revision that was never stored are not
     * affected: the editor may have moved on to another entity without closing this
     * one, and that session's write still has to reach the store.
     */
    private fun mayWrite(
        session: Int,
        revision: Int,
    ): Boolean = !isClosed(session) && revision > closedRevision

    /**
     * Forgets the autosave still scheduled for [draft], and clears its stored copy with
     * [clear], so the write cannot undo the clear.
     *
     * The two happen under [writeLock] — the same lock the autosave takes. A write already
     * in flight therefore lands *before* the clear, which removes it; a write that starts
     * afterwards sees the marker. A pending clear that is waiting for the lock is visible
     * to the collector's post-failure lock check because [writeLock] is FIFO: the clear runs
     * before that check, so a failure from an already-running obsolete write is not reported
     * to the user (#3258). The write itself is not cancelled — cancelling it would need a
     * persistence contract that guarantees no late committed write, which the current
     * Room/DraftStore writes do not give. The wait is the cost of keeping the no-resurrection
     * invariant.
     *
     * Only where the store is really cleared: the base [discard] deliberately does not call
     * this — it keeps its autosave entry as a safety net, and dropping a pending write there
     * would lose the last keystrokes instead (#2724).
     *
     * The catch is `Throwable` on purpose: the marker is rolled back for *every* failure —
     * the cancellation included — because a marker left behind would swallow the next write
     * of that draft. The exception is rethrown, so the cancellation propagates and nothing
     * is swallowed (#3258).
     */
    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation") // the marker is rolled back for every failure
    protected suspend fun forgetPendingAutosave(
        draft: D,
        clear: suspend () -> Unit,
    ) {
        writeLock.withLock {
            clearingDrafts += draft
            try {
                clear()
            } catch (e: Throwable) {
                clearingDrafts.remove(draft)
                throw e
            }
        }
    }

    /**
     * Writes the current draft to the store now, and closes the writer.
     *
     * This is the write a navigation owes: the screen that holds the draft asks for
     * the write *before* it leaves, so the write happens while the draft is still
     * alive — a failed write can still be reported to the user, who still has the
     * text on screen.
     *
     * Under the same lock the debounced autosave and the explicit [save] take: two
     * writes of the same entity must not overtake each other, or the *older* text is
     * the one that lands last.
     *
     * The draft is read **inside** the lock. A write that is already in flight may
     * have changed what the draft says — a note this editor created now exists — and
     * a write built from the copy taken before the lock would create it a second time.
     *
     * The write repeats until the draft stops changing under it: the editor stays
     * editable while the write runs, so a keystroke in that window is text no store
     * holds, and the caller is about to leave the screen. [isSettled] decides whether
     * the draft that was written is still the draft on screen — it compares *content*,
     * because the flags are not content: a write clears them, so comparing whole
     * drafts would read every write as a change.
     *
     * The writer of the session the close was asked for is sealed **when the close is
     * requested**, not when the last write completes. That is what makes the closing
     * write the **last** write of its session: a write that was queued behind it
     * carries an older snapshot, and it is refused instead of landing on top of the
     * text the editor just stored. The seal belongs to the editing session the close
     * was asked for, so it survives the editor moving on to another entity — and a
     * write that fails rolls the seal back, because the editor stays open and the
     * text the user still sees has to reach the store.
     *
     * The result carries the draft that was written, so the caller can tell what is
     * on disk. The result is an [Either], never an exception: [persist] is an open
     * function and an implementation may satisfy it by throwing rather than by
     * returning [Either.Left]. A throw that escaped here would cancel the caller's
     * coroutine and the write would fail silently — the same hole [save] closes with
     * its own catch. Cancellation still propagates: a cancelled write is not a failed
     * write.
     *
     * @param isSettled Compares the draft that was written with the live draft.
     * @return The draft that was written, or the failure that stopped the write.
     */
    @Suppress("TooGenericExceptionCaught") // a write must not lose the user's work silently
    protected suspend fun writeNowAndClose(
        isSettled: (written: D, live: D) -> Boolean,
    ): Either<AppError, D> =
        try {
            closingWrite(isSettled)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "write failed: ${e.toMessage()}" }
            Either.Left(AppError.Persistence(e.toMessage(), code = "draft.write_failed", cause = e))
        }

    /**
     * The write [writeNowAndClose] performs: it repeats until the draft stops changing
     * under the write, and it closes the writer of the session it was asked for.
     */
    private suspend fun closingWrite(isSettled: (written: D, live: D) -> Boolean): Either<AppError, D> {
        // The session this close belongs to, captured with the request: the seal it sets
        // belongs to the session that asked for the close, not to whatever session happens
        // to be current when the lock is granted.
        val session = writerSession
        // The seal goes up with the *request*, not with the last write. A write that is
        // queued behind the closing write carries an older snapshot, and it must not land
        // after the closing write — not even when the editor moves on to another entity
        // while the write runs, and not even when the seal is the only thing that keeps
        // it out.
        val sealedBefore = closedWriterSession
        closedWriterSession = maxOf(sealedBefore, session)
        // The revision watermark is where the closing write's own writes left it: a
        // failed write stored nothing *of its own*, so the autosave of the text the
        // user still sees has to be allowed to run.
        val revisionBefore = closedRevision
        var written = false
        return try {
            val outcome = closeLoop(session, isSettled)
            written = outcome is Either.Right
            outcome
        } finally {
            if (!written) {
                // The write failed: the editor stays open, so the writer has to stay open
                // too — otherwise the autosave of the text the user still sees would be
                // refused for the rest of the editor's life.
                closedWriterSession = sealedBefore
                // The watermark does not go back below what this closing write ALREADY
                // committed. The closing write repeats until the draft stops changing,
                // and an earlier repetition may have stored its text before a later one
                // failed. Rolling the watermark back to where it was before the close
                // would let a write that is queued behind the closing write — carrying
                // an older snapshot — land on top of the text that was committed.
                closedRevision = maxOf(revisionBefore, closedRevision)
            }
        }
    }

    /**
     * The loop of the closing write: it writes the live draft until the draft stops
     * changing under the write.
     *
     * The draft is read **inside** the lock: a write that is already in flight may have
     * changed what the draft says, and a draft built from the copy taken before the
     * lock would write the older text.
     *
     * The lock is held for the **whole** loop, not for one repetition of it. A write
     * that is queued while the closing write runs used to slip in between two
     * repetitions and put an older snapshot into the store — the closing write then
     * stored the newest text again, so the store ended up right, but the older text had
     * been written (and synced) in between. Holding the lock for the whole loop makes
     * the closing write atomic: no other write lands before it, and a write that is
     * still queued when it ends lands after it — where the revision seal refuses it if
     * it carries an older snapshot.
     */
    private suspend fun closeLoop(
        session: Int,
        isSettled: (written: D, live: D) -> Boolean,
    ): Either<AppError, D> = writeLock.withLock { closeUnderLock(session, isSettled) }

    /**
     * The repetitions of the closing write, run with the writer's lock held.
     *
     * @param session The editing session the close was requested for. The settle marks
     *   *that* session as settled, so a writer that moved on to another entity in the
     *   meantime keeps accepting edits.
     * @see closeLoop for why the lock is held for the whole write and not for one
     * repetition of it.
     */
    private suspend fun closeUnderLock(
        session: Int,
        isSettled: (written: D, live: D) -> Boolean,
    ): Either<AppError, D> {
        while (true) {
            val snapshot = draftState.value
            when (val result = persist(snapshot.value)) {
                is Either.Left -> {
                    return Either.Left(result.error)
                }

                is Either.Right -> {
                    // What was stored is now the newest thing the store holds: every
                    // write that carries an older snapshot is refused, whatever
                    // session it belongs to. The draft this write stored may belong
                    // to a LATER session than the one the close was requested for —
                    // the editor can move on to another entity while the write runs
                    // — and that session is not sealed, so the session alone cannot
                    // keep the older snapshot out.
                    closedRevision = maxOf(closedRevision, snapshot.revision)
                    val settled = isSettled(snapshot.value, draftState.value.value)
                    if (settled) {
                        // The writer settled: the store holds what the editor showed.
                        // From here on the draft takes no more changes — the seal
                        // refuses to write them, so accepting one would leave the
                        // draft describing text that no store holds.
                        settledWriterSession = maxOf(settledWriterSession, session)
                        return Either.Right(snapshot.value)
                    }
                }
            }
        }
    }

    /** Current draft value. Use inside [updateDraft] transforms. */
    protected val draft: D get() = draftState.value.value

    init {
        vmScope.launch {
            // 1. Restore persisted draft first — seed-if-empty, run to completion
            //    before autosave starts so a slow restore can't lose a race to the
            //    user's first keystroke (see `restore` kdoc above).
            val restored = restore()
            if (restored != null && draftState.value.value == initialDraft && !draftState.isDirty) {
                draftRevision++
                draftState.open(Sessioned(restored, writerSession, draftRevision))
            }

            // 2. First evaluation of the UI state. It cannot happen in the
            //    initial-state expression above because validate() is an open
            //    member: calling it from this class's constructor would run
            //    before a subclass's own properties are initialized. Running it
            //    from the launched coroutine happens after construction, so
            //    implementations may safely read their own state. Validation
            //    errors stay out of this first pass — they belong to user edits,
            //    not to the draft the editor was opened with.
            pushUiState(includeValidationError = false)

            // 3. Debounced silent autosave loop — starts only after restore settles.
            //
            // The catches here are [runCatchingCancellable]'s and [Exception]-bounded on
            // purpose: cancellation propagates, a fatal `Error` propagates to vmScope's
            // handler, and everything an autosave or a callback can throw ordinarily ends
            // up in [onAutosaveError]. A callback that threw *outside* the guard would end
            // this collector and take autosave with it for the rest of the editor's life —
            // silently, since the editor would look alive while nothing was being stored.
            draftState.current
                .drop(1)
                .debounce(autosaveDebounceMs.milliseconds)
                .collect { snapshot ->
                    // The session the snapshot belongs to, carried by the snapshot itself.
                    // The editor can move on to another entity while this write waits for
                    // the lock, and a write of the previous session must not pass for a
                    // write of the current one: that is what would let it land after the
                    // closing write and put the older text back into the store.
                    //
                    // The revision travels with it for the same reason, one step finer: a
                    // snapshot of a LATER session can be older than the one the closing
                    // write stored, and the session alone cannot tell the two apart.
                    val current = snapshot.value
                    val session = snapshot.session
                    val revision = snapshot.revision
                    val writeResult = autosaveOnce(current, session, revision)
                    writeResult.fold(
                        onSuccess = { written ->
                            // A draft that was skipped never reached storage, so the subclass
                            // is not told that it did.
                            if (written) {
                                runCatchingCancellable { onAutosaved(current) }
                                    .onFailure { onAutosaveError(it) }
                            }
                        },
                        onFailure = { error ->
                            // A write that failed for a draft the editor is already clearing
                            // is not an autosave failure the user can act on — the clear is
                            // waiting for it, and it will remove whatever landed (#3258).
                            // writeLock is FIFO: a forgetPendingAutosave waiting on the lock
                            // runs before this check, so concurrent clears cannot hide each other.
                            val obsolete =
                                withContext(NonCancellable) {
                                    writeLock.withLock {
                                        val isObsolete = clearingDrafts.remove(current)
                                        pendingFailureCheckDrafts -= current
                                        isObsolete
                                    }
                                }
                            if (!obsolete) {
                                onAutosaveError(error)
                            }
                        },
                    )
                }
        }
    }

    /**
     * The autosave of one draft, with the failure bookkeeping around it.
     *
     * The decision and the write take the same lock: a clear that raced this write would
     * otherwise be read as stale, and the draft comes back.
     *
     * The catches are `Throwable` on purpose. A failure of *any* kind has to leave the
     * failure marker in place, and the obsolete-failure check has to run for it; both
     * exceptions are rethrown, so a cancellation propagates and nothing is swallowed.
     */
    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation")
    private suspend fun autosaveOnce(
        current: D,
        session: Int,
        revision: Int,
    ): Result<Boolean> =
        try {
            runCatchingCancellable {
                writeLock.withLock {
                    if (!mayWrite(session, revision)) {
                        // The closing write stored a draft that is not older than this one:
                        // this write carries an older snapshot, and writing it would put the
                        // older text back into the store. A refused write touches nothing:
                        // not the store, not the clear markers.
                        false
                    } else {
                        // Debounce emits only the latest value; any marker for a different
                        // draft was superseded and will never be consumed by the collector,
                        // so keep it from poisoning a future edit back to that value (#3258).
                        clearingDrafts.removeAll(clearingDrafts.filter { it != current }.toSet())
                        if (clearingDrafts.remove(current)) {
                            false
                        } else {
                            try {
                                autosave(current)
                                true
                            } catch (e: Throwable) {
                                // Keep open() from clearing an active clear marker while this
                                // failure waits for its obsolete-failure check (#3258 re-review).
                                pendingFailureCheckDrafts += current
                                throw e
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                writeLock.withLock { pendingFailureCheckDrafts -= current }
            }
            throw t
        }

    /**
     * Recomputes [DraftUiState] from [draftState] + the current saving flag and publishes it.
     *
     * @param includeValidationError Whether a live validation failure should be
     *   surfaced in [DraftUiState.error]. False for the initial pass, which only
     *   needs [DraftUiState.isSaveEnabled] / [DraftUiState.isDirty].
     */
    private fun pushUiState(includeValidationError: Boolean = true) {
        val current = draftState.value.value
        val validationError = safeValidate(current)
        updateState { state ->
            state.copy(
                draft = current,
                isSaveEnabled = validationError == null && !state.isSaving,
                // Recomputed on every edit so a validation error disappears as
                // soon as the draft becomes valid. A persistence error set by
                // [save] is cleared the same way — the user has moved on.
                error = if (includeValidationError) validationError else state.error,
                isDirty = draftState.isDirty,
            )
        }
    }

    /**
     * Mutates the draft. Recomputes validation and dirty state atomically —
     * there is no window where the UI can observe the new draft paired with a
     * stale error flag.
     */
    fun updateDraft(transform: (D) -> D) {
        if (isWriterSettled()) {
            // The closing write settled and the screen is on its way out. The seal
            // refuses to write this edit — the session is closed — so accepting it
            // would leave the draft describing text that no store holds, and the
            // keystroke would be lost exactly like the one #2724 is about. The
            // editor's input is closed while the close runs, so there is nothing to
            // type here.
            return
        }
        // The value carries the session it belongs to: a write that carries this
        // snapshot has to know which session produced it. And the revision, which says
        // how old the snapshot is — a write may not land when it is not newer than what
        // the closing write stored.
        draftState.edit { current ->
            val next = transform(current.value)
            if (next == current.value) {
                // Nothing changed: the revision stays, the flow does not emit, and no
                // write is scheduled for an edit that changed nothing.
                current
            } else {
                draftRevision++
                Sessioned(next, writerSession, draftRevision)
            }
        }
        pushUiState()
    }

    /**
     * Switches to a new entity (e.g. user opened a different note in the same VM).
     * Cancels any in-flight autosave for the old entity.
     * Caller is responsible for checking [isDirty] and prompting save if needed.
     */
    fun open(newDraft: D) {
        if (sameEntity(draftState.value.value, newDraft) && !isClosed(writerSession)) {
            // The same entity, and the session that holds it is still open: nothing
            // changes, so nothing is emitted and no write is scheduled.
            return
        }
        // A new editing session: the drafts of two sessions are two sessions, and a
        // write that belongs to the previous one must not be counted for this one. The
        // number is what the writers remember when they capture their snapshot.
        //
        // The session advances even when the entity is the same one: the editor may have
        // closed that entity — the closing write sealed its session — and opened it
        // again, and a write of the new session must not be refused because of the seal
        // the closed one left behind.
        writerSession++
        draftRevision++
        draftState.open(Sessioned(newDraft, writerSession, draftRevision))
        vmScope.launch {
            writeLock.withLock {
                clearingDrafts.retainAll { it in pendingFailureCheckDrafts }
            }
        }
        updateState { it.copy(isSaving = false, error = null) }
        pushUiState()
    }

    /**
     * Whether [incoming] is the entity the editor already holds, which makes [open] a
     * no-op.
     *
     * **Private, not an extension point.** It was `protected open` and promised as the
     * seam for draft types that wrap an entity id — the repo has none. Both real editors
     * ([TaskDraft] carries the scope in its draft, `Editing` carries the note id) want
     * "a different draft is a different open", which is plain equality. An override was
     * also unenforceable where it mattered: [open] calls it *before* the draft moves, so
     * a wrong implementation wedges the editor on the first entity, and no caller can
     * observe the difference until then. Restore it as a seam when a draft type exists
     * whose two *edited* copies of one entity must not reset each other.
     */
    private fun sameEntity(
        current: D,
        incoming: D,
    ): Boolean = current == incoming

    /** Override to return a human-readable validation error, or null if valid. */
    protected abstract fun validate(draft: D): String?

    /**
     * [validate] as the base class calls it: an implementation that throws
     * degrades to a validation error instead of escaping.
     *
     * `validate` is invoked from two places — from [pushUiState] on every
     * keystroke, and from `save()`. Both are reachable from `onIntent`, which the
     * UI calls directly, so a throwing validator used to propagate out of a text
     * change and take the composition down rather than mark the draft invalid.
     *
     * The catch is [Exception], matching [runCatchingCancellable]: a validator has no
     * business failing fatally, and turning an `Error` into a snackbar would leave the
     * user to "fix" the draft against a failure no edit can repair.
     */
    @Suppress("TooGenericExceptionCaught") // the point is to catch *anything* an open fun throws
    private fun safeValidate(draft: D): String? =
        try {
            validate(draft)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "validate failed: ${e.toMessage()}" }
            e.toMessage("Validation failed")
        }

    /** Persist the draft. Return [Either.Right] on success, [Either.Left] on failure. */
    protected abstract suspend fun persist(draft: D): Either<AppError, Unit>

    /**
     * Called after a successful explicit [save], with the draft that was persisted.
     *
     * **Return the draft the save should be compared against, or null to leave the
     * checkpoint on [saved] as it is.** A subclass that adjusts the draft here — NoteEditor
     * clears its own dirty flag, because the text is on disk — returns the adjusted value,
     * computed from `saved`. It must **not** read the live draft for that: the editor keeps
     * accepting keystrokes while this hook suspends, and a keystroke that lands in that
     * window is unsaved text, not part of what the save stored.
     *
     * The return value is the whole guard against the subtle bug this replaced: taking the
     * checkpoint from the live draft after the hook blessed whatever the user typed
     * meanwhile, `isDirty` went false with text no store held, and the back guard stopped
     * asking before dropping it.
     */
    protected open suspend fun onSaved(saved: D): D? = null

    /**
     * Called once, right after a successful explicit [save], to clear whatever
     * [autosave] persisted (e.g. delete the draft-store entry). Default is a
     * no-op, which means the autosave store and the "real" store are expected
     * to be the same target — if they're not, override this, otherwise a
     * stale autosave entry for an already-saved entity will linger and get
     * restored by [restore] the next time this editor opens.
     */
    protected open suspend fun clearAutosave() {}

    /**
     * Called when autosave fails. Default logs the error.
     * Override to surface DB/network failures to the UI (NoteEditor requires this).
     */
    protected open fun onAutosaveError(e: Throwable) {
        logger.e(e) { "autosave failed: ${e.toMessage()}" }
        crashReporter.report(e, "draft.autosave_failed")
    }

    /**
     * Called after a successful autosave. The [DraftState] checkpoint is
     * intentionally NOT moved here: [discard] must keep reverting to the last
     * *explicitly saved* state, not the last autosaved one. Override to clear
     * draft-local dirty/new flags (e.g. NoteEditor's `Editing.isDirty` field).
     */
    protected open fun onAutosaved(current: D) {}

    /**
     * Explicit save: validates, persists, checkpoints the draft, clears
     * autosave storage, calls [onSaved].
     * Guarded against concurrent calls (race condition prevention).
     *
     * ## Which failures become a snackbar and which escape
     * Ordinary failures — a refused [persist], a `Left`, a thrown [Exception], a
     * rejected draft — become [DraftUiState.error] and the draft is left untouched, so
     * the user's text survives a failed save. A fatal [Error] (OOM, StackOverflow) is
     * **not** caught here: it propagates out of this coroutine to [vmScope]'s
     * `CoroutineExceptionHandler`, which reports it as `background.coroutine_failed` and
     * does not kill the process. Swallowing it instead would show the user a snackbar
     * about a failure no edit can repair. This `finally` still re-enables the button.
     * See `2026-11-26-the-draft-keeps-one-value-and-one-snapshot.md`.
     *
     * **Not `open`, deliberately.** The failure handling below — the `catch`
     * that turns a thrown [persist] into a visible error — is the whole point of
     * this method, and an overridable one can be bypassed: a subclass that
     * reimplemented `save()` would silently reintroduce the bug that
     * `2026-09-30-draft-save-failure-and-testtag-honesty.md` fixed, because the
     * protection lives in *this* body rather than in the type. An implementation
     * that needs different behaviour overrides [persist] or [validate], which
     * are still open and are the intended extension points.
     */
    @Suppress("TooGenericExceptionCaught") // a save must not lose the user's work silently
    fun save() {
        if (currentState.isSaving) return
        updateState { it.copy(isSaving = true) }
        vmScope.launch {
            try {
                val currentDraft = draftState.value
                // The session the draft belongs to, captured with it: the writer compares
                // it under the lock, so a save that was queued before the editor closed is
                // refused even if the editor has already moved on to another entity.
                val session = currentDraft.session
                val revision = currentDraft.revision
                val validationError = safeValidate(currentDraft.value)
                if (validationError != null) {
                    // Logged, like the throw arm below. Only the throw arm used to
                    // write anything, so a draft rejected by validation or refused by
                    // persist left no trace outside the screen — and the screen's only
                    // signal is a snackbar that is gone within seconds. That is why
                    // CreateTaskFlowTest's save failure took six Gradle runs to place:
                    // the evidence the harness captured had nothing in it.
                    logger.e { "save rejected by validation: $validationError" }
                    updateState { it.copy(error = validationError, isSaving = false) }
                    return@launch
                }
                // Under the same lock as the autosave: the two write the same entity, and
                // an in-flight save must not be overtaken by — or overtake — a newer write.
                //
                // A closed writer refuses the save: the closing write already stored the
                // live draft, which holds everything this save captured, and writing the
                // captured copy now would put the older text back into the store.
                val result =
                    writeLock.withLock {
                        if (mayWrite(session, revision)) persist(currentDraft.value) else null
                    }
                when (result) {
                    null -> {
                        // Nothing was written, and nothing has to be: the closing write
                        // is the last one, and it stored the draft this save captured.
                    }

                    is Either.Left -> {
                        val message = result.error.toMessage("Save failed")
                        // With the cause, so the log carries the stack and not just the
                        // message. A `Left` that arrives without one is indistinguishable
                        // from a plain refusal once it has crossed the use case boundary.
                        logger.e(result.error.cause) { "save refused: $message" }
                        updateState { it.copy(error = message) }
                    }

                    is Either.Right -> {
                        // The checkpoint is the draft that was *written*, not whatever the
                        // draft holds now: the editor stays editable through every suspension
                        // below, so a keystroke can arrive at any of them, and blessing it as
                        // saved would leave `isDirty` false over text no store holds.
                        draftState.checkpoint(currentDraft)
                        pushUiState()
                        // With the clear, under one lock: the write the debounce may still
                        // hold for this draft would otherwise put it back.
                        forgetPendingAutosave(currentDraft.value) { clearAutosave() }
                        // The hook tells us what to compare against, and can only speak
                        // about the draft it was given — never about the live one. That is
                        // how NoteEditor's own dirty-flag adjustment is still honoured while
                        // a keystroke during the same hook stays unsaved
                        // (`2026-11-09-the-saved-draft-is-the-one-the-save-left.md`).
                        val asSaved = onSaved(currentDraft.value)
                        if (asSaved != null) {
                            // The revision stays: the save hook re-stamps the draft it was
                            // given, it does not change the text the user typed.
                            draftState.checkpoint(Sessioned(asSaved, session, revision))
                            pushUiState()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // `validate` and `persist` are open functions an implementation
                // may satisfy by throwing rather than by returning Either.Left.
                // Without this the throw cancelled the save coroutine, `finally`
                // re-enabled the button, and the save failed silently — no error
                // state, no snackbar, no log. That is how a Compose UI test for
                // the task editor presented: every assertion on the editor was
                // green and the saved task simply never appeared.
                //
                // Bounded at [Exception] on purpose: a fatal `Error` is not a save
                // failure the user could act on, and the kdoc's policy is that it
                // escapes to vmScope's handler instead of becoming a snackbar.
                logger.e(e) { "save failed: ${e.toMessage()}" }
                crashReporter.report(e, "draft.save_failed")
                updateState { it.copy(error = e.toMessage("Save failed")) }
            } finally {
                updateState { it.copy(isSaving = false) }
            }
        }
    }

    /**
     * Discards changes and reverts the draft to the last checkpoint (the last
     * explicit [save], or the restored/initial draft if never saved).
     *
     * Does NOT clear [autosave] storage: the autosave entry is a standing
     * safety net, not part of this editor's visible undo. If you want a hard
     * reset that also forgets the autosaved copy, call [clearAutosave]
     * explicitly after [discard].
     */
    fun discard() {
        draftState.discard()
        // The reverted value belongs to the session that is current now, and it is a
        // change of the draft: the revision grows, so a write that carries the text the
        // user just discarded is refused.
        draftRevision++
        draftState.edit { Sessioned(it.value, writerSession, draftRevision) }
        updateState { it.copy(isSaving = false, error = null) }
        pushUiState()
    }

    /** Dismisses the current error banner. */
    fun dismissError() {
        updateState { it.copy(error = null) }
    }

    /**
     * Launches an async side-effect on the current draft (e.g. AI refinement).
     * Re-tapping with the same [key] cancels the prior in-flight operation.
     *
     * @param key Deduplication key — typically a string constant like `"ai-improve"`.
     * @param operation Suspend function receiving the current draft, returning a result.
     * @param onResult Called with the current draft and result. Return a new draft to
     *   update the editor, or null to leave the draft unchanged.
     * @param onEvent Optional — return an event to emit after a successful result.
     */
    fun <R> launchDraftEffect(
        key: Any,
        operation: suspend (current: D) -> R,
        onResult: (current: D, result: R) -> D?,
        onEvent: (result: R) -> E? = { null },
    ) {
        effectJobs
            .remove(key)
            ?.cancel()
        effectJobs[key] =
            vmScope.launch {
                val before = draftState.value.value
                val result = operation(before)
                onResult(before, result)?.let { updateDraft { _ -> it } }
                onEvent(result)?.let { emit(it) }
            }
    }
}

/** UI state emitted by [DraftMviViewModel]. */
data class DraftUiState<D>(
    val draft: D,
    val isSaveEnabled: Boolean = false,
    val error: String? = null,
    val isDirty: Boolean = false,
    val isSaving: Boolean = false,
)
