package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.toAppError
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/**
 * Pull phase of the sync cycle.
 *
 * Polls the server's feed for new events for the active sync scope, applies them
 * via registered handlers, and reports outcomes via [SyncPhaseReporter].
 */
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
     * The shadow of what the server holds, kept current on pull so a lost-race
     * revert restores the server's state (and its claims) rather than a stale
     * snapshot. Nullable so callers that do not need the shadow (tests) can omit it.
     */
    private val shadowDao: SyncShadowDao? = null,
) {
    private val log = Logger.withTag("PullPhase")

    /**
     * The owner whose account-scoped profile snapshot is already reconciled in
     * this pull phase. A process that just upgraded from a legacy client may hold
     * a cursor past profile events it was never allowed to receive; the snapshot
     * restores live profiles and tombstones regardless of the cursor. Tracking the
     * owner rather than a boolean also covers signing into another account in the
     * same process. A failed reconciliation is not marked done, so the next pull
     * retries it.
     */
    private var profileSnapshotSynchronizedForOwner: String? = null

    /**
     * What one pulled event did, from the loop's point of view.
     */
    private sealed interface PullStep {
        /** Applied cleanly — the cursor may advance past it. */
        data object Done : PullStep

        /** Another profile's event. Skipped, and the cursor still advances. */
        data object Skipped : PullStep

        /**
         * Applied by no means, and never will be: the payload was absent or was not a
         * document. The cursor advances — the same bytes will arrive again, and blocking
         * here would end the account's sync over one unusable row — but the event is
         * counted as dropped and the reason is logged.
         */
        data class AppliedButUnusable(val reason: String) : PullStep

        /**
         * Not applied, and a later attempt might succeed. The cursor stays here, so the
         * event is delivered again next cycle.
         */
        data object Unappliable : PullStep
    }

    /**
     * Applies one event to [scope], or says why it was not applied.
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
    ): PullStep {
        if (!event.belongsTo(scope)) return PullStep.Skipped
        // Merge the received HLC into the local clock so the local device advances to
        // meet the remote clock. Without this, a device behind a day never catches up
        // and loses every field conflict silently (#179).
        event.hlc?.let {
            // The clock factory loads its node id and its stored clock in the
            // background, and a pull on a freshly started instance can reach the
            // merge before those loads are done. The merge waits for them here:
            // a pull that failed on a clock that was not ready yet lost the event
            // it was carrying, and the row it belonged to never arrived.
            hlcFactory.awaitReady()
            hlcFactory.tock(it)
        }
        val handler = getHandlers()[event.entityType] ?: return PullStep.Unappliable
        return when (val outcome = handler.apply(event)) {
            is ApplyOutcome.Applied -> {
                refreshShadow(event, scope)
                PullStep.Done
            }

            is ApplyOutcome.Skipped -> {
                PullStep.AppliedButUnusable(outcome.reason)
            }

            is ApplyOutcome.Failed -> {
                PullStep.Unappliable
            }
        }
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
     */
    private suspend fun refreshShadow(
        event: SyncEvent,
        scope: SyncScope,
    ) {
        val dao = shadowDao ?: return
        val data = event.data as? kotlinx.serialization.json.JsonObject ?: return
        if (event.eventType == SyncEventType.DELETED) return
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
        val updated =
            dao.updateConfirmed(
                ownerId = shadowScope.ownerId,
                profileId = shadowScope.profileId,
                entityType = event.entityType.key,
                entityId = event.entityId,
                json = json,
            )
        if (updated == 0) {
            dao.upsert(
                SyncShadowEntity(
                    ownerId = shadowScope.ownerId,
                    profileId = shadowScope.profileId,
                    entityType = event.entityType.key,
                    entityId = event.entityId,
                    confirmedJson = json,
                ),
            )
        }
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
    ): PhaseResult<PullSummary> {
        val session = authRepository.currentSession.value
        if (session !is Session.SignedIn) {
            phases.setStatus(SyncEngineStatus.Idle)
            return PhaseResult.NotRun
        }

        phases.setStatus(SyncEngineStatus.Pulling)
        return pullWithSession(scope, sinceLsn)
    }

    /**
     * Runs the paginated pull loop for a signed-in session.
     * Returns [PhaseResult.Failed] on any error (stalled event, network exception).
     */
    private suspend fun pullWithSession(
        scope: SyncScope,
        sinceLsn: Long,
    ): PhaseResult<PullSummary> =
        try {
            val snapshotFailure = reconcileProfileSnapshot(scope)
            if (snapshotFailure != null) {
                phases.pullFailed(snapshotFailure, sinceLsn)
                return PhaseResult.Failed(snapshotFailure)
            }
            when (val result = pullPages(scope, sinceLsn)) {
                is PageResult.Ok -> {
                    phases.setStatus(SyncEngineStatus.Idle)
                    PhaseResult.Ok(result.summary)
                }

                is PageResult.Stalled -> {
                    PhaseResult.Failed(result.error)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val error = e.toAppError()
            phases.pullFailed(error, sinceLsn)
            PhaseResult.Failed(error)
        }

    /**
     * Applies the server's account-scoped profile snapshot through the normal
     * profile handler. Idempotent: live documents upsert the profile, tombstones
     * remove it with its content. Runs before the feed so newer feed events apply
     * after the snapshot.
     */
    private suspend fun reconcileProfileSnapshot(scope: SyncScope): AppError? {
        if (profileSnapshotSynchronizedForOwner == scope.ownerId) return null
        val documents =
            fetchProfileSnapshot().getOrElse { failure ->
                return failure as? AppError ?: failure.toAppError()
            }
        val error = applyProfileSnapshotDocuments(documents)
        if (error == null) {
            profileSnapshotSynchronizedForOwner = scope.ownerId
        }
        return error
    }

    private suspend fun fetchProfileSnapshot(): Result<List<JsonObject>> =
        try {
            Result.success(api.getProfileSnapshot())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e.toAppError())
        }

    private suspend fun applyProfileSnapshotDocuments(documents: List<JsonObject>): AppError? {
        if (documents.isEmpty()) return null
        val handler =
            getHandlers()[DocType.Profile] ?: return AppError.Persistence(
                "The profile snapshot cannot be applied: no profile handler is registered",
                code = "sync.profile_snapshot_unavailable",
            )
        for (document in documents) {
            val error = applyProfileSnapshotDocument(document, handler)
            if (error != null) return error
        }
        return null
    }

    private suspend fun applyProfileSnapshotDocument(
        document: JsonObject,
        handler: EntityApply,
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
            } catch (e: Throwable) {
                return e.toAppError()
            }
        return when (outcome) {
            ApplyOutcome.Applied -> {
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
        }
    }

    /**
     * Executes the pagination loop and returns the pull outcome.
     * On a [PageResult.Stalled], records the failure and returns [PhaseResult.Failed].
     */
    private suspend fun pullPages(
        scope: SyncScope,
        sinceLsn: Long,
    ): PageResult {
        var maxLsn = sinceLsn
        var readFrom = sinceLsn
        var stalled: String? = null
        var received = 0
        var applied = 0
        var dropped = 0

        var keepGoing = true
        while (keepGoing) {
            val page =
                api.getEventsSincePage(
                    sinceLsn = readFrom,
                    limit = PULL_PAGE_SIZE,
                    capabilities = SyncContract.CURRENT_CAPABILITIES,
                )
            if (page.protocolViolations.isNotEmpty()) {
                page.protocolViolations.forEach { violation ->
                    dropped++
                    phases.protocolViolation(
                        AppError.Network(violation.reason, code = violation.code),
                    )
                }
            }
            if (page.events.isEmpty() && !page.hasMore && page.protocolViolations.isEmpty()) {
                val next = maxOf(readFrom, page.nextLsn)
                if (next > readFrom) maxLsn = maxOf(maxLsn, next)
                keepGoing = false
            } else {
                received += page.events.size
                val outcome = applyPage(page.events, scope)
                applied += outcome.applied
                dropped += outcome.dropped
                stalled = outcome.stalled

                val next =
                    maxOf(
                        readFrom,
                        outcome.maxLsn,
                        page.events.maxOfOrNull { it.serverLsn } ?: readFrom,
                        page.nextLsn,
                    )
                if (stalled != null) {
                    maxLsn = maxOf(maxLsn, outcome.maxLsn)
                    keepGoing = false
                } else if (next <= readFrom) {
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

        // Persist the server LSN so the next pull resumes from this point.
        stateRepository.setLastLsn(scope, maxLsn)
        stateRepository.recordSuccessfulSync(scope, clock.now().toEpochMilliseconds())

        if (stalled != null) {
            val error =
                AppError.Persistence(
                    "Sync stopped: $stalled. The events after it will keep arriving, " +
                        "and this device will not apply them until that one can be.",
                    code = "sync.pull_stalled",
                )
            phases.recordPullResult(Result.failure(error))
            phases.setStatus(SyncEngineStatus.Failure(error))
            return PageResult.Stalled(error, received, applied, dropped)
        }

        val summary = PullSummary(received, applied, dropped)
        phases.recordPullResult(Result.success(summary))
        return PageResult.Ok(summary, maxLsn)
    }

    /** Result of [pullPages]. */
    private sealed class PageResult {
        data class Ok(val summary: PullSummary, val maxLsn: Long) : PageResult()

        data class Stalled(val error: AppError, val received: Int, val applied: Int, val dropped: Int) : PageResult()
    }

    /**
     * One page of the feed, dealt with, and what it cost.
     */
    private suspend fun applyPage(
        page: List<SyncEvent>,
        scope: SyncScope,
    ): PageOutcome {
        var applied = 0
        var dropped = 0
        var maxLsn = 0L
        var stalled: String? = null

        for (event in page) {
            when (val step = applyEvent(event, scope)) {
                PullStep.Done -> {
                    applied++
                    maxLsn = maxOf(maxLsn, event.serverLsn)
                }

                PullStep.Skipped -> {
                    dropped++
                    maxLsn = maxOf(maxLsn, event.serverLsn)
                }

                is PullStep.AppliedButUnusable -> {
                    dropped++
                    maxLsn = maxOf(maxLsn, event.serverLsn)
                    log.w {
                        "Skipping unusable event at lsn=${event.serverLsn}: ${step.reason}; " +
                            "cursor advances, the change is not applied"
                    }
                }

                PullStep.Unappliable -> {
                    dropped++
                    stalled = "an event this client cannot apply is at lsn=${event.serverLsn}"
                    log.w {
                        "Dropping event at lsn=${event.serverLsn} for type " +
                            "${event.entityType.key}; cursor stays at $maxLsn"
                    }
                    break
                }
            }
        }
        return PageOutcome(applied, dropped, maxLsn, stalled)
    }

    /** What one page of the feed cost, and whether it stopped early. */
    private data class PageOutcome(val applied: Int, val dropped: Int, val maxLsn: Long, val stalled: String?)
}
