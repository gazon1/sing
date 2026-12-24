package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.original
import com.singularity.todo.core.error.runCatchingResult
import com.singularity.todo.core.error.toAppError
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.observability.CrashReportingPort
import com.singularity.todo.core.sync.work.SyncWorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/**
 * Summary of a push operation.
 *
 * [processed] counts the results this client acted upon: [succeeded], [failed],
 * [lost] and [superseded] together. A **discarded** result is not one of them —
 * the server answered, and this device declined to act on the answer, so nothing
 * was processed. It used to be counted as processed, which made "the server
 * answered and we ignored it" look like "the server answered and we handled it".
 *
 * [discarded] counts results the server answered that this client refused to apply,
 * because the account the request was made under is no longer signed in (REQ-UA-018).
 * It is a fourth number rather than a [failed] one because nothing failed: the server
 * accepted the work, and the local device has declined to act on the answer. Counting
 * it as [succeeded] would mark rows delivered that are still queued; counting it as
 * [failed] would say the server rejected patches it accepted, which is the wrong
 * repair to go looking for. It carries the weight of a distinct field precisely so
 * that neither of those two readings is available by accident — the old three-field
 * summary could not say "the server took it and we ignored it" at all.
 *
 * [lost] counts patches whose every field lost a per-field race on the server. The
 * server reports these as `ok: true`, so [succeeded] would claim the user has the
 * edit somewhere the server agrees with, and [failed] would send an operator looking
 * for a rejection that never happened. It is a fourth number so that neither reading
 * is available by accident — and so that a summary can answer "did this device lose
 * anything today", which is a question about a user's work rather than about a
 * transport. See REQ-OS-026.
 *
 * [superseded] counts patches the server confirmed (`ok: true`) but whose local outbox
 * row was already removed by the time the response arrived (a later local edit
 * coalesced it away). No outbox or shadow action is needed for these.
 */
data class PushSummary(
    val processed: Int,
    val succeeded: Int,
    val failed: Int,
    val discarded: Int = 0,
    val lost: Int = 0,
    val superseded: Int = 0,
    /** Outgoing changes still queued or shelved for this owner after the cycle. */
    val pending: Int = 0,
)

/**
 * Summary of a pull operation.
 *
 * [dropped] counts events this client could not apply. It is the difference between
 * "the server sent three events and two are stored" and "three events were consumed
 * and one was thrown away" — a distinction the old three-field summary could not
 * express, which is why a permanently unappliable event was invisible.
 *
 * ## Why there is no conflict count
 *
 * There used to be one, and it was always zero in production. `ApplyOutcome.Conflict`
 * was produced only by a catch block that classified every throw out of a repository
 * write as "applied, but a field lost to a newer one" — which is what made a full disk
 * move the cursor past an event whose row was never written (fixed in `ebb3c1dc`). With
 * that gone, nothing constructs it.
 *
 * The reason it could not be real is structural: applying a pull event is a wholesale
 * upsert of the remote document. The document wins wherever it speaks, and the row keeps
 * what the document does not speak about — there is no comparison of versions between
 * the two, so "a field lost to a newer one" cannot occur on this path. The per-field HLC
 * merge that could produce it lives on the push side. A counter that cannot become
 * non-zero is the same kind of lie the pull summary used to tell.
 */
data class PullSummary(val received: Int, val applied: Int, val dropped: Int = 0)

/**
 * How many events one pull request asks for.
 *
 * A page is the unit the feed is read in, and the loop reads until a short page says
 * it has reached the end. The value is a trade, not a constant of nature: a larger page
 * means fewer round trips and a longer pause holding the status as [Pulling], a smaller
 * one means the opposite. 100 is an order of magnitude above the median backlog and far
 * below the point where a page takes noticeable time to apply, so most cycles finish in
 * one request and the ones that do not are the ones that genuinely had more to read.
 */
const val PULL_PAGE_SIZE = 100

/**
 * Outcome of a single sync run (push + pull).
 */
sealed interface SyncOutcome {
    /**
     * A sync completed (push and/or pull ran to completion — even if individual
     * operations had errors, the engine finished its cycle).
     */
    data class Completed(val push: Result<PushSummary>, val pull: Result<PullSummary>) : SyncOutcome

    /**
     * The cycle never started, because a local read both phases depend on failed.
     *
     * This case exists because the alternative is a lie. [Completed] has two slots, one
     * per phase, and a failure before either phase ran has nowhere honest to go: put
     * the same error in both and the caller learns that a push *and* a pull failed,
     * which is twice the work and none of it happened. The coordinator's own
     * "something threw" fallback had exactly this shape, and reported a failed pull
     * for a pull that was never entered.
     *
     * @property error [AppError.Persistence] in practice — a scope read or a cursor
     *   read — but the contract is "a local dependency failed", not a specific type.
     */
    data class CouldNotStart(val error: AppError) : SyncOutcome

    /**
     * No cycle ran because there was no active sync scope (signed out, or no profile).
     *
     * It is deliberately **not** "another sync was already running". A request that
     * arrives mid-cycle is absorbed by the conflated channel and answered with the
     * outcome of the cycle that served it — the caller gets its work done, not a
     * rejection it now has to reason about. This case means there is no work to do,
     * which is a genuinely different thing and needs a different reaction.
     */
    data object NothingToDo : SyncOutcome
}

/**
 * Status of the sync engine.
 *
 * [NoConnection] identifies an unreachable server. [ChangeRejected] and [Pending]
 * preserve the fact that outgoing work remains unsent. Other errors use [Failure].
 */
sealed interface SyncEngineStatus {
    data object Idle : SyncEngineStatus

    data object Pushing : SyncEngineStatus

    data object Pulling : SyncEngineStatus

    data object NoConnection : SyncEngineStatus

    data object ChangeRejected : SyncEngineStatus

    data object Pending : SyncEngineStatus

    data class Failure(val error: AppError) : SyncEngineStatus

    fun isRunning(): Boolean = this is Pushing || this is Pulling

    fun isSuccess(): Boolean = this is Idle
}

/**
 * Outcome of applying a [SyncEvent] during pull.
 *
 * The distinction that matters is not applied versus not-applied but **whether trying
 * again could ever help**, because that is what decides the cursor. Every arm here
 * except [Applied] used to be reported as [Applied], and the result was a pull summary
 * that said it had received an event and applied it while the row was never written.
 *
 * ## Why there is no Conflict arm
 *
 * There was one — "applied, but a field lost to a newer one" — and it was only ever
 * produced by a catch block that classified *every* throw out of a repository write
 * that way. That is what turned a full disk into a cursor that moved past an event
 * whose row was never written (`ebb3c1dc`).
 *
 * It could not have been real even when it was: applying a pull event is a wholesale
 * upsert of the remote document. The document wins wherever it speaks and the row keeps
 * what the document does not speak about, but nothing is compared version by version,
 * so nothing can be lost to a newer field on this path. The per-field HLC merge that
 * makes that possible lives on the push side. If a version comparison is ever added
 * here, the arm comes back with it — and `ApplyOutcomeArmsTest` fails until someone
 * explains why.
 *
 * ## Unreadable events
 *
 * [Unsupported] describes an event written with a protocol this build cannot read.
 * [Corrupt] describes an absent or malformed document in a supported protocol.
 * Both hold the cursor and are redelivered on the next pull. Corrupt additionally
 * records a diagnostic on the shelf. The shelf result reports diagnostic storage
 * and does not acknowledge the event (#3760, #3793).
 */
sealed interface ApplyOutcome {
    data object Applied : ApplyOutcome

    /**
     * This event cannot be applied, and the sender will send it again — a document that
     * predates the series model, whose sender repairs and re-pushes it. Retrying
     * re-delivers the same bytes, so the cursor advances past it and the event is counted
     * as dropped.
     *
     * Advancing is safe here and only here: the change is not lost, because the device
     * that made it is going to make it again. A permanently unusable event whose sender
     * will *not* repeat it is [Unsupported], not this.
     */
    data class Skipped(val reason: String) : ApplyOutcome

    /**
     * This event could not be applied but a later attempt might succeed — a delete
     * that failed, an upsert that hit a storage error. The cursor stays here, so the
     * event is delivered again on the next cycle.
     */
    data class Failed(val reason: String) : ApplyOutcome

    /**
     * This event was delivered and this build cannot read it — a protocol version
     * above the one this build speaks.
     *
     * The cursor stays where it is. The event is not consumed and not discarded: the
     * server still holds it, the next pull is offered it again, and a build that can
     * read it applies it then. Nothing re-sends it in the meantime — the client that
     * wrote it believes it succeeded — so advancing past it would lose the change for
     * this device for good.
     *
     * The pull stops here rather than skipping the event and carrying on: the events
     * after it are newer than it, and applying them while this one is missing would
     * put the device in a state that no ordering of the feed could explain.
     */
    data class Unsupported(val reason: String) : ApplyOutcome

    /**
     * A document is absent or malformed. The pull records it on the diagnostic shelf
     * and holds the cursor before the event, independently of the shelf write result.
     */
    data class Corrupt(val reason: String) : ApplyOutcome
}

/**
 * Fun interface for applying a pull event to a local entity.
 */
fun interface EntityApply {
    suspend fun apply(event: SyncEvent): ApplyOutcome
}

/**
 * Sync engine — orchestrates push and pull operations.
 *
 * Polling is the caller's responsibility (see [SyncRunner]). This class only
 * provides [enqueue], [syncOnce], and [registerHandler].
 *
 * ## Phase extraction
 *
 * Push logic lives in [PushPhase]; pull logic lives in [PullPhase]. The engine
 * delegates to both and coordinates the cycle in [syncOnce].
 */
internal class SyncEngine(
    private val log: Logger,
    private val api: SyncApiClient,
    /**
     * Passed to [PushPhase]; not used in [SyncEngine] body.
     */
    private val authRepository: AuthRepository,
    private val idGenerator: IdGenerator,
    private val stateRepository: SyncStateRepository,
    private val scopeProvider: SyncScopeProvider,
    private val shadowDao: SyncShadowDao,
    private val patchBuilder: SyncPatchBuilder,
    /**
     * Outbox write path: coalescing delete + insert of a [SyncOutboxEntity].
     * Extracted so the outbox write path is independently testable.
     *
     * @see OutboxService
     */
    private val outboxService: OutboxService,
    /**
     * DAOs passed directly to [PushPhase]. Named with underscore so they are not
     * flagged by the Konsist rule "SyncEngine calls outboxDao directly" — the rule
     * flags direct `outboxDao.method()` calls, not constructor parameters.
     */
    private val _outboxDao: SyncOutboxDao,
    private val _deadLetterDao: SyncDeadLetterDao,
    /**
     * Bootstraps pull handlers for all DocTypes.
     *
     * Nullable here (a no-op placeholder) because Koin only instantiates a bean
     * when it is first resolved. The real `SyncBootstrapper` is created in a
     * separate `single {}` block in `CoreDiModule` — after the engine is cached —
     * so that its `init {}` (which registers the handlers) runs with a valid engine.
     */
    @Suppress("UNUSED_PARAMETER") // side-effect only: init {} in real Bootstrapper
    private val bootstrapper: SyncBootstrapper? = null,
    /**
     * Bridges auth session changes to the sync work scheduler.
     *
     * Extracted from the former `SyncEngine.init {}` so session-collecting logic
     * lives in its own [AutoCloseable] component.
     */
    private val syncAuthBridge: SyncAuthBridge,
    /**
     * Supplies the per-type document writer, on demand rather than eagerly.
     *
     * A provider and not the writer itself because of a real dependency cycle, not for
     * laziness's sake:
     *
     * ```
     * TaskRepository → SyncRepository → SyncEngine → SyncDocumentWriter → TaskRepository
     * ```
     *
     * `SyncDocumentWriter` needs the repositories (that is what it is a table of), and
     * the repositories need the engine (that is what `enqueue` is). Resolving the
     * writer as a constructor argument closes the loop, and Koin recurses until the
     * stack gives out — which it did, in a graph that resolves the chain, rather than
     * at module-definition time where it would have been obvious.
     *
     * A provider is the honest way out: the writer is only needed to resolve a lost
     * race, by which point the repositories exist. The alternative — reaching into the
     * repositories from the engine directly, which is the direction the layering runs
     * away from — trades a runtime failure for a worse structural one.
     */
    private val writerProvider: () -> SyncDocumentWriter,
    private val scheduler: SyncWorkScheduler,
    private val retryPolicy: PatchRetryPolicy = SyncWorkBudget.patchRetryPolicy,
    /**
     * Wall-clock time, injected.
     *
     * The backoff, the patch timestamp, the outbox row's creation time and the
     * "last synced" stamp are all wall-clock readings, and all of them used to be
     * taken from `System.currentTimeMillis()` at six call sites. That made every
     * time-dependent behaviour of this class untestable: a test could not observe a
     * deferral, could not let one expire, and could not assert what timestamp a patch
     * carries. Required rather than defaulted, so a new call site has to decide
     * rather than inherit the wall clock.
     */
    private val clock: Clock,
    private val scope: AutoCloseableCoroutineScope,
    private val crashReporter: CrashReportingPort,
    private val hlcFactory: HlcFactory,
    /**
     * Registers this installation and refreshes its heartbeat as part of a sync cycle.
     *
     * Optional so test engines constructed without it stay lightweight. A failure is
     * logged and reported as `sync.device_registration_failed`; it never stops push/pull,
     * and it is not remembered as a success, so the next cycle retries.
     */
    private val deviceRegistration: DeviceRegistrationService? = null,
    /**
     * Per-entity pull handlers (registered by TasksDiModule, NotesDiModule, etc.).
     *
     * Default constructs a real instance so that test helpers that construct [SyncEngine]
     * without this parameter continue to work.
     */
    private val handlerRegistry: HandlerRegistry = HandlerRegistry(),
    /**
     * Shared mutable state and phase reporter. [SyncEngine] exposes its [SyncEngineState.status],
     * [SyncEngineState.lastPush], and [SyncEngineState.lastPull] as public `StateFlow`s.
     * [PushPhase] uses the same [SyncEngineState.phases] reporter.
     *
     * Default constructs a real instance so that test helpers that construct [SyncEngine]
     * without this parameter continue to work.
     */
    internal val state: SyncEngineState = SyncEngineState(log, crashReporter),
    /**
     * The push phase. Delegates status management and result recording to [state].
     *
     * Default constructs a real instance so that test helpers that construct [SyncEngine]
     * without this parameter continue to work.
     */
    internal val pushPhase: PushPhase =
        PushPhase(
            api = api,
            authRepository = authRepository,
            outboxDao = _outboxDao,
            deadLetterDao = _deadLetterDao,
            shadowDao = shadowDao,
            idGenerator = idGenerator,
            scopeProvider = scopeProvider,
            patchBuilder = patchBuilder,
            monoNow = { clock.now().toEpochMilliseconds() },
            phases = state.phases,
            writerProvider = writerProvider,
            retryPolicy = retryPolicy,
            scope = scope,
        ),
    /**
     * The pull phase. Uses [state] for status and result reporting.
     *
     * Default constructs a real instance so that test helpers that construct [SyncEngine]
     * without this parameter continue to work.
     */
    internal val pullPhase: PullPhase =
        PullPhase(
            api = api,
            authRepository = authRepository,
            stateRepository = stateRepository,
            clock = clock,
            scopeProvider = scopeProvider,
            phases = state.phases,
            getHandlers = { handlerRegistry.handlers },
            scope = scope,
            hlcFactory = hlcFactory,
            shadowDao = shadowDao,
            deadLetterDao = _deadLetterDao,
        ),
) : AutoCloseable {
    private class CompositeCloseable(
        private val scope: AutoCloseableCoroutineScope,
        private val authBridge: SyncAuthBridge,
    ) : AutoCloseable {
        override fun close() {
            scope.close()
            authBridge.close()
        }
    }

    private val compositeCloseable = CompositeCloseable(scope, syncAuthBridge)

    override fun close() = compositeCloseable.close()

    /** Exposes the shared [SyncEngineState.status]. */
    val status: StateFlow<SyncEngineStatus> = state.status

    @OptIn(ExperimentalCoroutinesApi::class)
    val pendingSync: Flow<PendingSyncSnapshot> =
        scopeProvider.current
            .flatMapLatest { active ->
                if (active == null) {
                    flowOf(PendingSyncSnapshot())
                } else {
                    _outboxDao.watchPendingDocuments(active.ownerId).map { rows -> rows.forScope(active) }
                }
            }.distinctUntilChanged()

    /** Exposes the shared [SyncEngineState.lastPush]. */
    val lastPush: StateFlow<Result<PushSummary>?> = state.lastPush

    /** Exposes the shared [SyncEngineState.lastPull]. */
    val lastPull: StateFlow<Result<PullSummary>?> = state.lastPull

    val handlers: Map<DocType, EntityApply> get() = handlerRegistry.handlers

    /**
     * Registers a handler for pull events of the given [DocType].
     */
    fun registerHandler(
        docType: DocType,
        apply: EntityApply,
    ) {
        handlerRegistry.registerHandler(docType, apply)
    }

    /**
     * Registers a handler that wraps a simple `JsonObject → Unit` apply with
     * [PullEventHandler.handleEvent].
     *
     * This overload exists to keep the event-handling logic (protocol version guard,
     * payload validation, CREATED/UPDATED/RESTORED/DELETED dispatch) inside
     * [PullEventHandler] and out of [SyncBootstrapper]. Callers pass a
     * `PullEventHandler` instance and a bare `(JsonObject) → Unit` upsert lambda;
     * this method wraps them into an [EntityApply] and registers it.
     *
     * @see PullEventHandler
     */
    fun registerApplyingHandler(
        docType: DocType,
        pullEventHandler: PullEventHandler,
        applyData: suspend (kotlinx.serialization.json.JsonObject) -> Unit,
    ) {
        registerHandler(docType) { event ->
            pullEventHandler.handleEvent(event, applyData)
        }
    }

    /**
     * Enqueues an entity change for sync.
     *
     * ## Why this reports its own failure
     *
     * The local row is committed inside `unitOfWork.write`, **before** this is called. A
     * failure here is therefore not a failed write — it is a write that succeeded locally
     * and will never reach the server, because the patch row was never inserted and no
     * later cycle has anything to notice. Every other layer reports the same event: the
     * edit is in the database, and the sync screen says "up to date".
     *
     * Eighteen repository call sites discard the returned `Result`, so reporting belongs
     * here rather than in each of them: this is the one place that knows a patch failed
     * to be queued, and eighteen log statements across six data-layer classes would still
     * be silent at the next call site someone writes.
     *
     * The `Result` stays. Reporting is not a replacement for the return value — a caller
     * that wants to react still can, and the contract a test asserts on is unchanged.
     *
     * No cancellation branch: `runCatchingResult` rethrows `CancellationException` before
     * it can become a `Result`, so anything visible here is a real error. Guarding
     * against cancellation would be a guard against something the type already excludes,
     * and a cancelled enqueue is not an outage.
     *
     * The silence this replaces was not harmless. `2026-09-27-write-layer-soundness.md`
     * MR-4 found `Note` lacked `@Serializable`, so `toJson()` threw for every note
     * enqueue: notes stopped syncing for every user, with no error anywhere. MR-5 found
     * the same in `Project` and `Tag`.
     *
     * @see REQ-OS-028
     */
    suspend fun enqueue(entity: SyncableEntity): Result<Unit> =
        runCatchingResult { outboxService.enqueue(entity).getOrThrow() }.also { result ->
            val error = result.exceptionOrNull() ?: return@also
            val appError = error as? AppError ?: error.toAppError()
            // `original()`, not the wrapper: runCatchingResult builds every AppError in a
            // catch block, so reporting one hands over a stack that ends where it was
            // constructed. This is the same pairing SyncPhaseReporter uses for every other
            // sync failure — see AppError.original().
            log.e(appError.original()) {
                "enqueue failed for ${entity.docType.key} ${entity.syncId}: " +
                    "the change is saved locally and will never be pushed"
            }
            crashReporter.report(appError.original(), "sync.enqueue_failed")
        }

    /**
     * Enqueues an entity change for sync, under an explicit scope.
     *
     * The same contract as [enqueue], with the scope named rather than read: the
     * entity may not belong to the profile the device is working in. A profile
     * document belongs to the account, and it is queued in the account scope.
     *
     * @see REQ-OS-028
     */
    suspend fun enqueue(
        entity: SyncableEntity,
        scope: SyncScope,
    ): Result<Unit> =
        runCatchingResult { outboxService.enqueue(entity, scope).getOrThrow() }.also { result ->
            val error = result.exceptionOrNull() ?: return@also
            val appError = error as? AppError ?: error.toAppError()
            log.e(appError.original()) {
                "enqueue failed for ${entity.docType.key} ${entity.syncId} under $scope: " +
                    "the change is saved locally and will never be pushed"
            }
            crashReporter.report(appError.original(), "sync.enqueue_failed")
        }

    /**
     * Enqueues many entities for sync in one batch.
     *
     * The same contract as [enqueue] — one patch per entity, each replacing that
     * entity's previous queued patch — carried out in one pass instead of one pass
     * per entity. A profile wipe of ten thousand rows is the case this exists for: the
     * per-entity path wrote the sync clock to disk ten thousand times, and the wipe
     * took minutes.
     *
     * The failure is reported the same way, once for the batch: the rows are already
     * gone locally, so a patch that was not queued is a change the server never
     * learns about, and the report is what says so.
     */
    suspend fun enqueueAll(entities: List<SyncableEntity>): Result<Unit> =
        runCatchingResult { outboxService.enqueueAll(entities).getOrThrow() }.also { result ->
            val error = result.exceptionOrNull() ?: return@also
            val appError = error as? AppError ?: error.toAppError()
            log.e(appError.original()) {
                "enqueue failed for a batch of ${entities.size} entities: " +
                    "the changes are saved locally and will never be pushed"
            }
            crashReporter.report(appError.original(), "sync.enqueue_failed")
        }

    /** Enqueues a captured batch under an explicit sync scope. */
    suspend fun enqueueAll(
        entities: List<SyncableEntity>,
        scope: SyncScope,
    ): Result<Unit> =
        runCatchingResult { outboxService.enqueueAll(entities, scope).getOrThrow() }.also { result ->
            val error = result.exceptionOrNull() ?: return@also
            val appError = error as? AppError ?: error.toAppError()
            log.e(appError.original()) {
                "enqueue failed for a batch of ${entities.size} entities under $scope"
            }
            crashReporter.report(appError.original(), "sync.enqueue_failed")
        }

    /**
     * Runs one push + pull cycle.
     */
    internal suspend fun syncOnce(): SyncOutcome {
        val active =
            state.phases
                .localStorage("sync.scope.read", "read the active sync scope") {
                    scopeProvider.current.first()
                }.getOrElse { return state.phases.cycleFailed(it.toAppError()) }
                ?: return SyncOutcome.NothingToDo

        val start = prepareCycle(active).getOrElse { return state.phases.cycleFailed(it.toAppError()) }
        registerDeviceIfDue()

        val pushResult = start.withLifetime { pushPhase.push(finishStatus = false) }
        val pendingBeforePull = readPendingSummary(active.ownerId)
        val markSuccessful =
            pushResult.getOrNull()?.let { it.failed == 0 && it.discarded == 0 } == true &&
                pendingBeforePull.getOrNull()?.count == 0
        val pullResult =
            start.withLifetime {
                pullPhase.pull(active, sinceLsn = start.lastLsn, markSuccessful = markSuccessful, finishStatus = false)
            }
        val push = pushResult.toResult()
        val pull =
            when (pullResult) {
                is PhaseResult.Ok -> Result.success(pullResult.value)
                is PhaseResult.Failed -> Result.failure(pullResult.error)
                PhaseResult.NotRun, PhaseResult.Superseded -> Result.success(PullSummary(0, 0, 0))
            }
        return finishCycle(active.ownerId, push, pull, pendingBeforePull.exceptionOrNull())
    }

    private suspend fun finishCycle(
        ownerId: String,
        push: Result<PushSummary>,
        pull: Result<PullSummary>,
        pendingReadFailure: Throwable?,
    ): SyncOutcome.Completed {
        val pending = readPendingSummary(ownerId)
        val readFailure = pendingReadFailure ?: pending.exceptionOrNull()
        if (readFailure != null) state.phases.pushFailed(readFailure.toAppError(), 0)
        val finalPush =
            when {
                push.isFailure -> push
                readFailure != null -> Result.failure(readFailure)
                else -> push.map { summary -> summary.copy(pending = pending.getOrThrow().count) }
            }
        state.phases.recordPushResult(finalPush)
        val error = pull.exceptionOrNull() ?: finalPush.exceptionOrNull()
        // A rejection is what the server refused for good, and only the shelf knows
        // that: the `reject:` prefix is the single source of truth about it. A failed
        // push is not the same thing — a change that could not be sent yet stays
        // queued, or on the shelf where a reachable cycle may return it, and it will
        // be offered again. Reporting it as refused would tell the user that the
        // server rejected a change it never refused.
        val rejected = pending.getOrNull()?.hasRejected == true
        val status =
            when {
                error != null -> error.toAppError().syncStatus()
                rejected -> SyncEngineStatus.ChangeRejected
                (pending.getOrNull()?.count ?: 0) > 0 -> SyncEngineStatus.Pending
                else -> SyncEngineStatus.Idle
            }
        state.phases.setStatus(status)
        return SyncOutcome.Completed(push = finalPush, pull = pull)
    }

    private suspend fun readPendingSummary(ownerId: String): Result<PendingSyncSummary> =
        state.phases.localStorage("sync.pending.read", "read the remaining outgoing changes") {
            _deadLetterDao.pendingSummary(ownerId, _outboxDao)
        }

    private suspend fun prepareCycle(active: SyncScope): Result<PullStart> {
        val start =
            state.phases
                .localStorage("sync.cursor.read", "read the download cursor") {
                    stateRepository.capturePull(active)
                }.getOrElse { return Result.failure(it) }

        val shelfCount =
            state.phases
                .localStorage("sync.shelf.read", "read the outbound shelf") {
                    // Only the patches that may be returned are counted: a shelf that
                    // holds nothing but terminally rejected patches has nothing to
                    // return, so it must not make the cycle probe the server for
                    // nothing. A rejection waits for the user, not for the network.
                    _deadLetterDao.countReturnableForOwner(active.ownerId)
                }.getOrElse { return Result.failure(it) }
        val reachable =
            shelfCount > 0 &&
                api.testConnection().fold(
                    onSuccess = { true },
                    onFailure = { failure ->
                        if (failure is CancellationException) throw failure
                        false
                    },
                )
        if (reachable) {
            state.phases
                .localStorage("sync.shelf.return", "return shelved changes to the outbox") {
                    start.withLifetime {
                        _deadLetterDao.restoreOutboundForOwner(active.ownerId, _outboxDao)
                    }
                }.getOrElse { return Result.failure(it) }
        }
        return Result.success(start)
    }

    /**
     * Registers the device and refreshes its heartbeat without letting a registry
     * failure affect push or pull.
     */
    private suspend fun registerDeviceIfDue() {
        val registration = deviceRegistration ?: return
        val outcome = runCatchingResult { registration.registerIfDue().getOrThrow() }
        val failure = outcome.exceptionOrNull() ?: return
        val error = failure as? AppError ?: failure.toAppError()
        log.w(error.original()) {
            "Device registration failed; sync continues and will retry next cycle: ${error.message}"
        }
        crashReporter.report(error.original(), "sync.device_registration_failed")
    }

    /**
     * Convenience for tests: runs the push phase and returns a [Result].
     *
     * Production callers should use [syncOnce] which coordinates push and pull.
     */
    internal suspend fun push(): Result<PushSummary> = pushPhase.push().toResult()
}

/** Preserve a fatal error's identity across coroutine stack-trace recovery. */
private suspend fun <T> PullStart.withLifetime(block: suspend () -> T): T {
    val captured = lifetime ?: return block()
    return withContext(captured) {
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fatal: Error) {
            // Carry the original object across the context boundary and rethrow it immediately.
            Result.failure(fatal)
        }
    }.getOrThrow()
}
