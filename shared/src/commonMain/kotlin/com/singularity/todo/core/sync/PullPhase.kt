package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.toAppError
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.coroutineContext
import kotlin.time.Clock

/**
 * Pull phase of the sync cycle.
 *
 * Polls the server's feed for new events for the active sync scope, applies them
 * via registered handlers, and reports outcomes via [SyncPhaseReporter].
 */
@Suppress("TooManyFunctions") // The pull is a pipeline, and each stage of it is a function.
internal class PullPhase(
    private val api: SyncApiClient,
    private val authRepository: AuthRepository,
    private val stateRepository: SyncStateRepository,
    private val clock: Clock,
    private val scopeProvider: SyncScopeProvider,
    private val phases: SyncPhaseReporter,
    private val getHandlers: () -> Map<DocType, EntityApply>,
    private val scope: AutoCloseableCoroutineScope,
    /**
     * Merges the HLC received from another device into the local clock.
     *
     * Called on every pulled event that carries an HLC. Without this, a device whose
     * wall clock is behind never catches up: every subsequent local patch loses every
     * field conflict to the server because the local HLC is still behind.
     *
     * @see HlcFactory.tock()
     * @see <a href="https://github.com/gazon1/sing/issues/179">GH #179</a>
     */
    private val hlcFactory: HlcFactory,
    /**
     * The shelf of things that gave up.
     *
     * Used by the pull path for one case only: an event whose payload arrived
     * and could not be read. The event is recorded here, so a remote change this
     * device could not apply is available for diagnosis. The cursor stays before
     * that event even after a successful shelf write.
     *
     * The write and trim form one diagnostic transaction. A failure is reported
     * separately, and the event is delivered again on the next pull.
     *
     * Required, and not nullable: a pull without a shelf would leave no diagnostic record of the malformed event. A missing shelf is a wiring mistake, and it has to be a mistake the
     * compiler refuses rather than a default nobody notices.
     */
    private val deadLetterDao: SyncDeadLetterDao,
    /**
     * The shadow of what the server holds, kept current on pull so a lost-race
     * revert restores the server's state (and its claims) rather than a stale
     * snapshot.
     *
     * Required, and not nullable: the shadow is the base the next push diffs
     * against, and a pull without one leaves that diff taken against nothing. It
     * used to be nullable with a default, and the production graph left it out —
     * so the pull silently skipped the shadow refresh while every test, which
     * built its own phase, passed. A missing shadow has to be a compile error
     * rather than a default nobody notices.
     */
    private val shadowDao: SyncShadowDao,
) {
    private val log = Logger.withTag("PullPhase")

    /**
     * The fetch stage of the pull.
     *
     * A field of its own so that the page the pull applies is the page the
     * pagination policy was asked about: the fetch and the arithmetic that decides
     * what to fetch next read the same page size and the same capabilities.
     */
    private val pageFetcher = PullPageFetcher(api)

    /**
     * The owner whose account-scoped profile snapshot is already reconciled in
     * this pull phase. A process that just upgraded from a legacy client may hold
     * a cursor past profile events it was never allowed to receive; the snapshot
     * restores live profiles and tombstones regardless of the cursor. Tracking the
     * owner rather than a boolean also covers signing into another account in the
     * same process. A failed reconciliation is not marked done, so the next pull
     * retries it.
     */
    private var profileSnapshotSynchronizedForOwner: Pair<String, String?>? = null

    /**
     * The LSN each account's profile snapshot was taken at, per owner.
     *
     * The snapshot is the account's state as of the moment it was read, and the feed
     * is a stream of documents as they were when their events were committed. An event
     * at or below the boundary was committed before the snapshot was read, so the
     * snapshot already carries it; applying the event afterwards would put the older
     * document back on top of the newer one — a regression the cursor would then make
     * permanent.
     *
     * Per owner, because the snapshot is account-scoped: one account's boundary says
     * nothing about another's events.
     */
    private val profileSnapshotBoundaryLsn = mutableMapOf<String, Long>()

    /**
     * What the validate/classify stage decided about an event, before anything was
     * applied to the local store.
     *
     * The stage answers one question — is this event applicable to this scope at
     * all — and it answers it without writing anything. What it finds is either a
     * reason not to apply the event, or the handler that will apply it.
     */
    private sealed interface PullVerdict {
        /** Another profile's event. Nothing to apply here. */
        data object NotMine : PullVerdict

        /**
         * The snapshot already carries this event: it was committed before the
         * snapshot was read, so the snapshot holds the newer document.
         */
        data object SupersededBySnapshot : PullVerdict

        /**
         * The event is applicable here. [handler] is the handler that applies it,
         * or null when this build has none for the event's type — a client that
         * cannot apply an event at all, which the apply stage turns into a
         * transient failure.
         */
        data class Applicable(val handler: EntityApply?) : PullVerdict
    }

    /**
     * The validate/classify stage: is this event applicable to [scope] at all?
     *
     * Three things decide it, and none of them writes anything:
     *
     * - the event belongs to another profile, so this device has nothing to apply;
     * - the account's snapshot already carries the event, so applying it would put
     *   an older document on top of the snapshot's newer one;
     * - whether this build has a handler for the event's type.
     *
     * The handler travels with the verdict, so the apply stage does not have to look
     * it up again — and, more to the point, the stage that decides *whether* to
     * apply and the stage that *does* the applying read the same registry at the same
     * moment. A handler registered between the two would otherwise be applied here
     * and refused there.
     */
    private fun classifyEvent(
        event: SyncEvent,
        scope: SyncScope,
    ): PullVerdict =
        when {
            !event.belongsTo(scope) -> PullVerdict.NotMine

            event.protocolVersion <= SyncProtocol.CURRENT_PROTOCOL_VERSION &&
                isSupersededBySnapshot(event, scope) -> PullVerdict.SupersededBySnapshot

            else -> PullVerdict.Applicable(getHandlers()[event.entityType])
        }

    /**
     * The apply stage: applies one event to [scope], or says what it became.
     *
     * ## Why HLC merging is done here rather than in the handler
     *
     * The handler is entity-specific and registered per DocType. The clock merge is
     * a global operation that belongs to the sync loop, not to individual entity handlers.
     * Merging here keeps every event on the same global clock timeline.
     */
    private suspend fun applyEvent(
        event: SyncEvent,
        scope: SyncScope,
    ): PullClassification =
        when (val verdict = classifyEvent(event, scope)) {
            PullVerdict.NotMine -> {
                PullClassification.SafeSkip()
            }

            PullVerdict.SupersededBySnapshot -> {
                PullClassification.Superseded
            }

            is PullVerdict.Applicable -> {
                // Merge the received HLC into the local clock so the local device advances to
                // meet the remote clock. Without this, a device behind a day never catches up
                // and loses every field conflict silently (#179).
                //
                // The merge happens before the handler is consulted, so that an event this
                // build has no handler for still moves the clock forward: the remote clock is
                // a fact about time, not about whether this client can read the event.
                event.hlc?.let {
                    // The clock factory loads its node id and its stored clock in the
                    // background, and a pull on a freshly started instance can reach the
                    // merge before those loads are done. The merge waits for them here:
                    // a pull that failed on a clock that was not ready yet lost the event
                    // it was carrying, and the row it belonged to never arrived.
                    hlcFactory.awaitReady()
                    hlcFactory.tock(it)
                }
                val handler = verdict.handler
                if (handler == null) {
                    // This build has no handler for the type: the event cannot be applied
                    // here, and the cursor holds so that a build that can read it applies
                    // it later.
                    PullClassification.TransientFailure()
                } else {
                    when (val outcome = handler.apply(event)) {
                        is ApplyOutcome.Applied -> {
                            if (refreshShadow(event, scope)) {
                                PullClassification.Applied
                            } else {
                                PullClassification.ScopeGone
                            }
                        }

                        is ApplyOutcome.Skipped -> {
                            // The sender will send it again, so the cursor may move past it.
                            PullClassification.SafeSkip(outcome.reason)
                        }

                        is ApplyOutcome.Corrupt -> {
                            PullClassification.Corrupt(outcome.reason)
                        }

                        is ApplyOutcome.Failed -> {
                            PullClassification.TransientFailure()
                        }

                        is ApplyOutcome.Unsupported -> {
                            PullClassification.Unsupported(outcome.reason)
                        }
                    }
                }
            }
        }

    /**
     * Whether the account's snapshot already carries this event.
     *
     * Only the types whose catch-up is a snapshot take part: the snapshot says nothing
     * about a task or a note, so a task event is never superseded by it however old it
     * is. The rule is the matrix's, read from [SyncContract.catchUp], so a type that
     * joins the protocol with a snapshot of its own is covered by the same rule.
     */
    private fun isSupersededBySnapshot(
        event: SyncEvent,
        scope: SyncScope,
    ): Boolean {
        if (SyncContract.catchUp(event.entityType) != SyncContract.CatchUp.ServerSnapshot) return false
        val boundary = profileSnapshotBoundaryLsn[scope.ownerId] ?: return false
        return event.serverLsn <= boundary
    }

    /**
     * Keeps the shadow current with the server's state (and its claims) for an
     * entity that was just pulled, so a later lost-race revert restores what
     * the server holds rather than a stale snapshot.
     *
     * Only CREATED/UPDATED/RESTORED events carry a document; DELETED and events
     * without data leave the shadow untouched. A missing shadow means the entity
     * was never pushed by this device, and one is inserted so the first push
     * diffs against the server's state instead of an empty base.
     *
     * The in-flight marker (if any) is preserved: only `confirmed_json` moves.
     *
     * @return whether the shadow was written. False when the scope's profile is gone:
     *   a shadow under a profile that was deleted while the pull was running is a row
     *   about a namespace nobody reads, and the pull must not carry on as if the
     *   event had been fully dealt with.
     */
    private suspend fun refreshShadow(
        event: SyncEvent,
        scope: SyncScope,
    ): Boolean {
        val data = event.data as? JsonObject ?: return true
        if (event.eventType == SyncEventType.DELETED) return true
        // A document of an account-scoped type — a profile — belongs to the account,
        // not to the profile this device happens to be working in. Its shadow is
        // written in the account scope, because that is the scope the local diff is
        // taken against: a shadow written under the working profile would be a
        // shadow of a row that was never queued there, and the next local edit would
        // be diffed against nothing.
        val shadowScope =
            if (event.entityType.isAccountScoped) scope.accountScope() else scope
        val json =
            com.singularity.todo.core.serialization.StableJson.encodeToString(
                kotlinx.serialization.json.JsonObject
                    .serializer(),
                data,
            )
        // One operation, and it says whether it happened: the shadow is what the
        // next push diffs against, and a shadow written under a profile that was
        // deleted while the pull was running is a row about a namespace nobody reads.
        //
        // The account scope has no profile row to ask about — it belongs to the
        // account itself — so the liveness guard inside the operation answers it
        // for the account scope and asks about the profile row for the rest.
        return shadowDao.confirmPulledEntity(
            ownerId = shadowScope.ownerId,
            profileId = shadowScope.profileId,
            entityType = event.entityType.key,
            entityId = event.entityId,
            json = json,
        )
    }

    /**
     * Pulls events from the server for [scope], starting after [sinceLsn].
     *
     * The caller reads and passes the cursor so the value applied is the value read —
     * re-reading inside would allow a profile switch between the read and write to store
     * one scope's position under another.
     */
    internal suspend fun pull(
        scope: SyncScope,
        sinceLsn: Long,
        markSuccessful: Boolean = true,
        finishStatus: Boolean = true,
    ): PhaseResult<PullSummary> {
        val session = authRepository.currentSession.value
        if (session !is Session.SignedIn) {
            if (finishStatus) phases.setStatus(SyncEngineStatus.Idle)
            return PhaseResult.NotRun
        }

        phases.setStatus(SyncEngineStatus.Pulling)
        return pullWithSession(scope, sinceLsn, markSuccessful, finishStatus)
    }

    /**
     * Runs the paginated pull loop for a signed-in session.
     * Returns [PhaseResult.Failed] on any error (stalled event, network exception).
     */
    @Suppress("TooGenericExceptionCaught") // a pull may fail in many ways; the fatal ones must escape
    private suspend fun pullWithSession(
        scope: SyncScope,
        sinceLsn: Long,
        markSuccessful: Boolean,
        finishStatus: Boolean,
    ): PhaseResult<PullSummary> =
        try {
            val snapshotFailure = reconcileProfileSnapshot(scope)
            if (snapshotFailure != null) {
                phases.pullFailed(snapshotFailure, sinceLsn)
                return PhaseResult.Failed(snapshotFailure)
            }
            when (val result = pullPages(scope, sinceLsn)) {
                is PageResult.Ok -> {
                    if (markSuccessful &&
                        !stateRepository.recordSuccessfulSync(scope, clock.now().toEpochMilliseconds())
                    ) {
                        val error =
                            AppError.Persistence(
                                "Sync stopped: the scope was erased before the successful-sync timestamp could be recorded.",
                                code = "sync.pull_scope_gone",
                            )
                        val stalled =
                            stalledPull(error, result.summary.received, result.summary.applied, result.summary.dropped)
                        PhaseResult.Failed(stalled.error)
                    } else {
                        phases.recordPullResult(Result.success(result.summary))
                        if (finishStatus) phases.setStatus(SyncEngineStatus.Idle)
                        PhaseResult.Ok(result.summary)
                    }
                }

                is PageResult.Stalled -> {
                    PhaseResult.Failed(result.error)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only recoverable failures are converted. A fatal `Error` — an
            // `OutOfMemoryError`, a `StackOverflowError` — is not a transport failure
            // and must not become an ordinary failed pull: it would be reported, and
            // the cycle would look like a network problem rather than the runtime
            // failure it is. Such an error escapes this boundary and takes the process
            // down, which is the correct outcome for a fatal runtime failure — the
            // same rule the push phase follows.
            val error = e.toAppError()
            phases.pullFailed(error, sinceLsn)
            PhaseResult.Failed(error)
        }

    /**
     * Applies the server's account-scoped profile snapshot through the normal
     * profile handler. Idempotent: live documents upsert the profile, tombstones
     * remove it with its content.
     *
     * ## How the snapshot and the feed are ordered
     *
     * The snapshot is the account's state *now*; the feed's events are documents as they
     * were when they were committed. The two overlap, and the older one must not land
     * on top of the newer one — so the snapshot states the LSN it was taken at, and the
     * events at or below that LSN are skipped (see [isSupersededBySnapshot]). The
     * ordering therefore does not depend on which of the two is read first: the
     * boundary decides.
     *
     * The snapshot runs before the feed, so a client that upgraded past profile events
     * has them restored even when the feed itself stops.
     */
    private suspend fun reconcileProfileSnapshot(scope: SyncScope): AppError? {
        val identity = scope.ownerId to coroutineContext[InboundLifetime]?.ownerToken
        if (profileSnapshotSynchronizedForOwner == identity) return null
        profileSnapshotBoundaryLsn.remove(scope.ownerId)
        val snapshot =
            fetchProfileSnapshot().getOrElse { failure ->
                return failure as? AppError ?: failure.toAppError()
            }
        val error = applyProfileSnapshotDocuments(snapshot.documents, scope)
        if (error == null) {
            profileSnapshotSynchronizedForOwner = identity
            // The boundary is recorded only after the snapshot has been applied: a
            // snapshot that failed to apply has not superseded anything.
            profileSnapshotBoundaryLsn[scope.ownerId] = snapshot.boundaryLsn
        }
        return error
    }

    /**
     * Fetches the account-scoped profile snapshot.
     *
     * Only recoverable failures are converted into an [AppError]. A fatal `Error` —
     * an `OutOfMemoryError`, a `StackOverflowError` — is a runtime failure, not a
     * transport failure, and must reach the caller of the pull unchanged; the same
     * rule the pull's own boundary follows.
     */
    @Suppress("TooGenericExceptionCaught") // a transport fails in many ways; the fatal ones must escape
    private suspend fun fetchProfileSnapshot(): Result<ProfileSnapshot> =
        try {
            Result.success(api.getProfileSnapshot())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e.toAppError())
        }

    private suspend fun applyProfileSnapshotDocuments(
        documents: List<JsonObject>,
        scope: SyncScope,
    ): AppError? {
        if (documents.isEmpty()) return null
        val handler =
            getHandlers()[DocType.Profile] ?: return AppError.Persistence(
                "The profile snapshot cannot be applied: no profile handler is registered",
                code = "sync.profile_snapshot_unavailable",
            )
        for (document in documents) {
            val error = applyProfileSnapshotDocument(document, handler, scope)
            if (error != null) return error
        }
        return null
    }

    /**
     * Applies one profile-snapshot document through the profile handler.
     *
     * As in [fetchProfileSnapshot], only recoverable failures become an [AppError];
     * a fatal `Error` escapes so it is not mistaken for a failed document.
     */
    @Suppress("TooGenericExceptionCaught") // a handler may fail in many ways; the fatal ones must escape
    private suspend fun applyProfileSnapshotDocument(
        document: JsonObject,
        handler: EntityApply,
        scope: SyncScope,
    ): AppError? {
        val entityId =
            (document["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return AppError.Network(
                    "A profile snapshot document has no string 'id'",
                    code = "sync.malformed_response",
                )
        val event =
            SyncEvent(
                serverLsn = 0,
                entityId = entityId,
                entityType = DocType.Profile,
                eventType = SyncEventType.UPDATED,
                data = document,
                createdAt = 0,
                protocolVersion = SyncProtocol.CURRENT_PROTOCOL_VERSION,
                profileId = "",
            )
        val outcome =
            try {
                handler.apply(event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return e.toAppError()
            }
        return when (outcome) {
            ApplyOutcome.Applied -> {
                // The shadow is the base the next local diff is taken against, so a
                // snapshot that does not update it leaves the next local edit diffing
                // against a state the server has already moved past.
                refreshShadow(event, scope)
                null
            }

            is ApplyOutcome.Skipped -> {
                val error =
                    AppError.Network(
                        "Profile snapshot document $entityId could not be applied: ${outcome.reason}",
                        code = "sync.profile_snapshot_failed",
                    )
                phases.protocolViolation(error)
                error
            }

            is ApplyOutcome.Failed -> {
                AppError.Persistence(
                    "Profile snapshot document $entityId could not be applied: ${outcome.reason}",
                    code = "sync.profile_snapshot_failed",
                )
            }

            is ApplyOutcome.Corrupt -> {
                val error =
                    AppError.Network(
                        "Profile snapshot document $entityId could not be read: ${outcome.reason}",
                        code = UNSUPPORTED_EVENT_CODE,
                    )
                phases.protocolViolation(error)
                error
            }

            is ApplyOutcome.Unsupported -> {
                // The snapshot is the account's current profile documents; a document
                // this build cannot read is the same standing condition as an
                // unreadable event in the feed — this app is too old for the server.
                val error =
                    AppError.Network(
                        "Profile snapshot document $entityId could not be read: ${outcome.reason}",
                        code = UNSUPPORTED_EVENT_CODE,
                    )
                phases.protocolViolation(error)
                error
            }
        }
    }

    /**
     * Executes the pagination loop and returns the pull outcome.
     * On a [PageResult.Stalled], records the failure and returns [PhaseResult.Failed].
     *
     * ## The stages
     *
     * The loop is the pull's pipeline, and each turn of it is one stage:
     *
     * - **fetch** — ask the server for the events after the current position;
     * - **validate** — read the page, and say which of its events may be applied;
     * - **apply** — classify and apply those events, and say where the cursor stands;
     * - **commit** — write the cursor, once, after the loop is over
     *   (see [finishPull]).
     *
     * The cursor is committed at the end and not per page: a page that applied
     * cleanly must not leave a cursor behind if the page after it stops the pull —
     * and the events of the first page would then be delivered again for nothing.
     */
    private suspend fun pullPages(
        scope: SyncScope,
        sinceLsn: Long,
    ): PageResult {
        var maxLsn = sinceLsn
        var readFrom = sinceLsn
        var stalled: Stalled? = null
        var received = 0
        var applied = 0
        var dropped = 0

        var keepGoing = true
        while (keepGoing) {
            // FETCH
            val page = pageFetcher.fetch(readFrom)
            // VALIDATE
            val validation = PullPageValidator.validate(page)
            if (validation.exhausted) {
                val next = PullPagination.nextPosition(readFrom, readFrom, null, page.nextLsn)
                if (PullPagination.hasProgress(next, readFrom)) maxLsn = maxOf(maxLsn, next)
                keepGoing = false
            } else {
                received += page.events.size
                // APPLY
                val outcome = applyPage(validation.readable, scope)
                applied += outcome.applied
                dropped += outcome.dropped
                stalled = outcome.stalled ?: validation.violation?.let {
                    phases.protocolViolation(AppError.Network(it.reason, code = it.code))
                    unreadableEvent(it.serverLsn, it.reason)
                }

                val next =
                    PullPagination.nextPosition(
                        readFrom = readFrom,
                        appliedMaxLsn = outcome.maxLsn,
                        pageMaxEventLsn = page.events.maxOfOrNull { it.serverLsn },
                        pageNextLsn = page.nextLsn,
                    )
                if (stalled != null) {
                    maxLsn = maxOf(maxLsn, outcome.maxLsn)
                    keepGoing = false
                } else if (!PullPagination.hasProgress(next, readFrom)) {
                    log.w {
                        "The feed returned no position past lsn=$readFrom; " +
                            "stopping rather than asking again for the same page"
                    }
                    maxLsn = maxOf(maxLsn, outcome.maxLsn)
                    keepGoing = false
                } else {
                    readFrom = next
                    maxLsn = maxOf(maxLsn, next)
                    keepGoing = page.hasMore
                }
            }
        }

        return finishPull(scope, maxLsn, stalled, received, applied, dropped)
    }

    /**
     * Persists the readable prefix. A stalled event leaves the cursor before it.
     * The successful-sync mark is written only after the pull finishes and the
     * outgoing changes have been accepted.
     */
    private suspend fun finishPull(
        scope: SyncScope,
        maxLsn: Long,
        stalled: Stalled?,
        received: Int,
        applied: Int,
        dropped: Int,
    ): PageResult {
        // Persist the server LSN so the next pull resumes from this point. On a
        // stalled pull this is the position *before* the event that could not be
        // handled: the events before it are done and need not be read again, and
        // the event itself is delivered again.
        //
        // The write is guarded by the profile's own row, and the guard is inside the
        // write's transaction: a profile deleted while the pull was running takes its
        // sync state with it, and a cursor written afterwards would be a cursor for a
        // profile nobody holds any more — an orphan row that says the events before it
        // are done, for a history that has just been erased.
        val cursorMoved = stateRepository.setLastLsn(scope, maxLsn)
        if (!cursorMoved) {
            // The scope is gone: nothing this pull writes can be kept, and the cycle
            // cannot be reported as a successful one for a profile that does not exist.
            return stalledPull(
                AppError.Persistence(
                    "Sync stopped: the profile this pull belongs to was deleted. Its cursor " +
                        "and its shelved events went with it, and nothing is written into a " +
                        "profile that is not there.",
                    code = "sync.pull_scope_gone",
                ),
                received,
                applied,
                dropped,
            )
        }

        if (stalled != null) {
            return stalledPull(stalled.error, received, applied, dropped)
        }

        val summary = PullSummary(received, applied, dropped)
        return PageResult.Ok(summary, maxLsn)
    }

    /**
     * Reports a pull that stopped, and says so the same way every time.
     */
    private fun stalledPull(
        error: AppError,
        received: Int,
        applied: Int,
        dropped: Int,
    ): PageResult.Stalled {
        phases.recordPullResult(Result.failure(error))
        phases.setStatus(SyncEngineStatus.Failure(error))
        return PageResult.Stalled(error, received, applied, dropped)
    }

    /** Result of [pullPages]. */
    private sealed class PageResult {
        data class Ok(val summary: PullSummary, val maxLsn: Long) : PageResult()

        data class Stalled(val error: AppError, val received: Int, val applied: Int, val dropped: Int) : PageResult()
    }

    /**
     * One page of the feed, dealt with, and what it cost.
     *
     * ## The stages
     *
     * The page arrives already validated (see [PullPageValidator]); this is the
     * apply stage. Each event is classified, and the classification is looked up in
     * the cursor-policy table ([PullCursorPolicyTable]) for two answers: may the
     * cursor pass this event, and is it counted as applied or dropped.
     *
     * The table answers those two questions; the classification answers the third
     * one — which error the pull stops with — and only for the classifications that
     * hold the cursor. Nothing here decides on its own what the cursor does.
     */
    private suspend fun applyPage(
        page: List<SyncEvent>,
        scope: SyncScope,
    ): PageOutcome {
        var applied = 0
        var dropped = 0
        var maxLsn = 0L
        var stalled: Stalled? = null

        for (event in page) {
            // One exit for the loop. A step that stops the page says so here,
            // and the loop leaves once — two breaks in one loop are two places
            // to forget one of them.
            val classification = applyEvent(event, scope)
            val policy = PullCursorPolicyTable.forClassification(classification)
            when (policy.tally) {
                PullEventTally.Applied -> applied++
                PullEventTally.Dropped -> dropped++
                PullEventTally.NotCounted -> Unit
            }
            if (policy.cursor == PullCursorDecision.Advance) {
                maxLsn = maxOf(maxLsn, event.serverLsn)
                logSkipped(event, classification)
            } else {
                stalled = stallAt(event, scope, classification, maxLsn)
            }
            if (stalled != null) break
        }
        return PageOutcome(applied, dropped, maxLsn, stalled)
    }

    /**
     * Logs an event the cursor passed over.
     *
     * Only the events that were refused for a reason are worth a line: another
     * profile's event is routine, and a page of them says nothing. The refusal is
     * worth a line because the change is not in the local store, and the cursor has
     * passed it.
     */
    private fun logSkipped(
        event: SyncEvent,
        classification: PullClassification,
    ) {
        val reason = (classification as? PullClassification.SafeSkip)?.reason ?: return
        log.w {
            "Skipping unusable event at lsn=${event.serverLsn}: $reason; " +
                "cursor advances, the change is not applied"
        }
    }

    /**
     * The pull's answer to an event the cursor may not pass: why the pull stops.
     *
     * The four classifications that hold the cursor are four different facts, and
     * they are reported under four different conditions: an event this build cannot
     * read is a standing condition about the server, a malformed document goes on
     * the diagnostic shelf, an event this client cannot apply is a per-event
     * failure, and a scope that is gone is a scope that cannot hold anything.
     */
    private suspend fun stallAt(
        event: SyncEvent,
        scope: SyncScope,
        classification: PullClassification,
        maxLsn: Long,
    ): Stalled =
        when (classification) {
            is PullClassification.Corrupt -> {
                stallCorruptEvent(event, scope, classification.reason)
            }

            is PullClassification.Unsupported -> {
                unreadableEvent(event.serverLsn, classification.reason)
            }

            is PullClassification.TransientFailure -> {
                log.w {
                    "Dropping event at lsn=${event.serverLsn} for type " +
                        "${event.entityType.key}; cursor stays at $maxLsn"
                }
                Stalled(
                    AppError.Persistence(
                        "Sync stopped: an event this client cannot apply is at " +
                            "lsn=${event.serverLsn}. $STALL_TAIL",
                        code = "sync.pull_stalled",
                    ),
                )
            }

            PullClassification.ScopeGone -> {
                Stalled(
                    AppError.Persistence(
                        "Sync stopped: the profile this pull belongs to was deleted.",
                        code = "sync.pull_scope_gone",
                    ),
                )
            }

            // The classifications that advance the cursor never stall: the policy
            // table says the cursor may pass them, so the loop never asks. A pull
            // that reached one anyway has a table that does not know it, and it must
            // not advance the cursor silently.
            PullClassification.Applied,
            PullClassification.Superseded,
            is PullClassification.SafeSkip,
            -> {
                Stalled(
                    AppError.Persistence(
                        "Sync stopped: an event this client cannot apply is at " +
                            "lsn=${event.serverLsn}. $STALL_TAIL",
                        code = "sync.pull_stalled",
                    ),
                )
            }
        }

    private suspend fun stallCorruptEvent(
        event: SyncEvent,
        scope: SyncScope,
        reason: String,
    ): Stalled =
        when (val shelved = recordCorruptEvent(event, scope, reason)) {
            ShelfOutcome.Shelved -> {
                log.w { "Corrupt event at lsn=${event.serverLsn} is shelved; cursor holds before it" }
                unreadableEvent(event.serverLsn, reason)
            }

            is ShelfOutcome.Failed -> {
                log.e(shelved.error) {
                    "The undecodable event at lsn=${event.serverLsn} could not be shelved; cursor holds before it"
                }
                Stalled(
                    AppError.Persistence(
                        "Sync stopped: an undecodable event at lsn=${event.serverLsn} " +
                            "could not be shelved. $STALL_TAIL",
                        code = "sync.pull_stalled",
                        cause = shelved.error,
                    ),
                )
            }
        }

    private fun unreadableEvent(
        lsn: Long,
        reason: String,
    ): Stalled {
        val error =
            AppError.Network(
                "Sync stopped: an event this app cannot read is at lsn=$lsn ($reason). $STALL_TAIL",
                code = UNSUPPORTED_EVENT_CODE,
            )
        log.w { error.message.orEmpty() }
        phases.protocolViolation(error)
        return Stalled(error)
    }

    /**
     * Shelves an event this device could not read.
     *
     * The row carries the payload as it arrived — the bytes that could not be
     * decoded are the evidence — together with the reason the decode failed, and
     * it belongs to the account and the profile that received the event.
     *
     * The key is derived from the event, so the same event delivered twice is the
     * same row: the second sighting is ignored rather than replacing the first,
     * and it only counts one more delivery.
     *
     * ## What a failed write means
     *
     * The outcome reports whether the diagnostic was recorded. A failure is handed
     * to the caller, while either outcome holds the cursor before the event and
     * allows redelivery from the server.
     *
     * The write and the trim that follows it are one operation on the shelf's side
     * (see `SyncDeadLetterDao.shelveInboundAndTrim`): a trim that failed means the
     * shelf is not in a state this caller can vouch for, and a write whose row is
     * not on the shelf when it ends means the event is not on record at all. Either
     * way the event is not reported as shelved, and the cursor stays before it.
     *
     * Cancellation is not a failure to report: [runCatchingCancellable] re-throws
     * it, so a cancelled pull stops where the caller asked it to stop.
     */
    private suspend fun recordCorruptEvent(
        event: SyncEvent,
        scope: SyncScope,
        reason: String,
    ): ShelfOutcome {
        val now = clock.now().toEpochMilliseconds()
        val payload =
            event.data?.let { StableJson.encodeToString(JsonElement.serializer(), it) }.orEmpty()
        val row =
            SyncDeadLetterEntity(
                patchId =
                    SyncDeadLetterEntity.corruptEventId(
                        ownerId = scope.ownerId,
                        profileId = scope.profileId,
                        lsn = event.serverLsn,
                        entityType = event.entityType.key,
                        entityId = event.entityId,
                    ),
                ownerId = scope.ownerId,
                profileId = scope.profileId,
                entityId = event.entityId,
                entityType = event.entityType.key,
                payload = payload,
                createdAt = now,
                failedAt = now,
                // One delivery: this is the first time the device has seen it.
                attempts = 1,
                lastError = reason,
            )
        // One operation: the row is written, the shelf is checked, and the shelf is
        // trimmed around it, in one transaction on the shelf's own side. Written as
        // separate statements, the account could be erased in between and the pull
        // would report a shelved event that is no longer on record.
        val shelved =
            runCatchingCancellable {
                deadLetterDao.shelveInboundAndTrim(
                    row = row,
                    keep = SyncWorkBudget.inboundShelfRows,
                )
            }.getOrElse { return ShelfOutcome.Failed(it) }
        if (!shelved) {
            // The write did not leave the row on the shelf: the event is not on
            // record, and the cursor must not move past it. The write is refused
            // when the profile the event belongs to is gone — the shelf row would be
            // a row under a profile nobody holds any more, and the profile's delete
            // takes the shelf with it.
            return ShelfOutcome.Failed(
                IllegalStateException(
                    "the event is not on the shelf: it could not be written, or the profile " +
                        "it belongs to was deleted while the pull was running",
                ),
            )
        }
        return ShelfOutcome.Shelved
    }

    /**
     * What became of an event that could not be read.
     *
     * Two answers, because there are two situations and they mean different
     * things to diagnostics. Both hold the cursor:
     *
     * - [Shelved] — the diagnostic row is written, and the cursor stays before the event.
     * - [Failed] — the row could not be written, or the shelf could not be trimmed
     *   around it, so the change is not on record anywhere; the cursor must stay
     *   before the event.
     */
    private sealed interface ShelfOutcome {
        data object Shelved : ShelfOutcome

        data class Failed(val error: Throwable) : ShelfOutcome
    }

    /** What one page of the feed cost, and whether it stopped early. */
    private data class PageOutcome(val applied: Int, val dropped: Int, val maxLsn: Long, val stalled: Stalled?)

    /**
     * Why the pull stopped, and what the failure is called.
     *
     * The two stalls are different facts, and they are reported under different codes
     * so a dashboard can tell them apart: an event this build cannot read is a
     * standing condition about the server (this app is too old, and an update is what
     * ends it), while an event this client cannot apply is a per-event failure.
     */
    private data class Stalled(val error: AppError)

    private companion object {
        /**
         * The code for a standing condition: the server holds an event (or a snapshot
         * document) this build cannot read.
         *
         * Separate from `sync.pull_stalled`, which is the per-event failure. This one
         * says the same thing every cycle until the app is updated, so it is grouped on
         * its own.
         */
        const val UNSUPPORTED_EVENT_CODE = "sync.unsupported_event"

        /** The tail every stall message ends with, so the two stalls read alike. */
        const val STALL_TAIL =
            "The events after it will keep arriving, and this device will not apply them " +
                "until that one can be."
    }
}
