package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.auth.accountIdOrNull
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.error.toAppError
import com.singularity.todo.core.ids.IdGenerator
import com.singularity.todo.core.serialization.StableJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject

/**
 * Push phase of the sync cycle.
 *
 * Sends pending patches to the server, reconciles the outbox and shadow store with the
 * server response, and reports outcomes via [SyncPhaseReporter].
 *
 * ## D1 — Superseded outcome
 *
 * When the server confirms a patch (`ok: true`) but the local outbox no longer holds
 * a row for it (because a later local edit coalesced it away before the response
 * arrived), the patch is **superseded** — not failed. `result.patchId` lookup in the
 * plan snapshot yields `null`, which is the signal.
 *
 * ## D2 — Captured scope for dead-letter
 *
 * The dead-letter is filed under the **row's** owner rather than under the scope that
 * happens to be active when the answer arrives: a profile switch between the request
 * and the answer would otherwise file the dead-letter under the wrong owner.
 *
 * ## Two scopes in one request
 *
 * One request carries the active profile's rows and the account's rows — the profile
 * documents, which belong to the account rather than to one of its profiles. Each patch
 * says which scope its row lives in, and the shadow of each row is settled under that
 * scope: the plan's scope names only the active profile, so settling a profile
 * document's shadow under it would leave a marker that nothing ever clears.
 */
const val PUSH_BATCH_SIZE = 100

internal class PushPhase(
    private val api: SyncApiClient,
    private val authRepository: AuthRepository,
    private val outboxDao: SyncOutboxDao,
    private val deadLetterDao: SyncDeadLetterDao,
    private val shadowDao: SyncShadowDao,
    private val idGenerator: IdGenerator,
    private val scopeProvider: SyncScopeProvider,
    private val patchBuilder: SyncPatchBuilder,
    private val monoNow: () -> Long,
    private val phases: SyncPhaseReporter,
    private val writerProvider: () -> SyncDocumentWriter,
    private val retryPolicy: PatchRetryPolicy,
    private val scope: AutoCloseableCoroutineScope,
    /**
     * Stable installation id for the wire request. Null keeps older test constructions
     * generating the per-request id they were written against.
     */
    private val deviceIdProvider: DeviceIdProvider? = null,
) {
    private val log = Logger.withTag("PushPhase")

    /** One reading of the monotonic clock. */
    private fun now(): Long = monoNow()

    /**
     * Pushes all pending patches to the server.
     */
    internal suspend fun push(finishStatus: Boolean = true): PhaseResult<PushSummary> {
        val session = authRepository.currentSession.value
        val signedIn = session is Session.SignedIn
        if (signedIn) phases.setPushStatus(isPushing = true)

        if (!signedIn) {
            if (finishStatus) phases.setPushStatus(isPushing = false)
            return PhaseResult.Ok(PushSummary(0, 0, 0))
        }

        var succeeded = 0
        var failed = 0
        var lost = 0
        var superseded = 0
        var discarded = 0
        var processed = 0

        var batches = 0
        // The rows this cycle claimed, and the moment each batch was claimed.
        // A claim is what `getPending` filters on, so a row that keeps it is a
        // row that is never sent again — and the claim is taken *before* the
        // request, so only the outcome can take it back.
        //
        // The list accumulates rather than being replaced: a cycle sends as
        // many batches as the queue holds, and the batch before the last one
        // is just as claimed as the last one. Overwriting the list left every
        // earlier batch claimed for good.
        //
        // The moment travels with the rows because it is the guard: the release
        // clears a row only where the claim is still this cycle's, so a row
        // another cycle took over is left alone.
        //
        // The owner travels with them too: the release gives the rows back
        // under the owner they were claimed under, not under whoever is signed
        // in when the release runs. The account can change under a cycle, and a
        // release that followed the current scope would give nothing back —
        // leaving the user's edits claimed for good.
        val claimed = mutableListOf<ClaimedBatch>()
        try {
            while (batches < 1000) {
                batches++
                val plan =
                    planPush().getOrElse { error ->
                        phases.pushFailed(error.toAppError(), 0)
                        phases.setPushStatus(isPushing = false)
                        return PhaseResult.Failed(error.toAppError())
                    }
                val ready = (plan as? PushPlan.Ready) ?: break

                // The rows are already claimed — [planPush] claims them before it
                // hands the plan over, and hands the plan over only when the
                // claim succeeded. This is where the cycle learns which rows it
                // holds.
                claimed +=
                    ClaimedBatch(
                        ids = ready.pending.map { it.patchId },
                        ownerId = ready.scope.ownerId,
                        token = ready.claimToken,
                    )

                val result = pushWithPlan(ready, session)
                when (result) {
                    is PhaseResult.Ok -> {
                        val s = result.getOrThrow()
                        succeeded += s.succeeded
                        failed += s.failed
                        lost += s.lost
                        superseded += s.superseded
                        discarded += s.discarded
                        processed += s.processed
                    }

                    is PhaseResult.Failed -> {
                        phases.setPushStatus(isPushing = false)
                        return result
                    }

                    else -> {}
                }
            }

            if (batches >= 1000) {
                log.w { "push loop reached the batch cap; unsent patches remain queued for the next cycle" }
            }
            val summary =
                PushSummary(
                    processed = processed,
                    succeeded = succeeded,
                    failed = failed,
                    lost = lost,
                    superseded = superseded,
                    discarded = discarded,
                )
            phases.recordPushResult(Result.success(summary))
            if (finishStatus) phases.setPushStatus(isPushing = false)
            return PhaseResult.Ok(summary)
        } finally {
            // The rows this cycle claimed go back onto the queue.
            //
            // Every path out of the cycle needs it: an answer that was discarded
            // because the account changed under the request, and a request that
            // failed and never came back. A row that keeps its claim is a row
            // `getPending` never offers again — the user's edit sits in the
            // outbox and is never delivered. Releasing a row the server already
            // answered for is not a mistake: the server reports the duplicate as
            // a lost race, and that path is built for it.
            //
            // The release runs in a context that is not cancelled any more, and
            // its failure does not replace the push's own result: a push that
            // was delivered must not be reported as failed because the queue
            // could not be tidied.
            //
            // One call per batch, with the moment that batch was claimed and the
            // owner it was claimed under: the release clears a row only where
            // the claim is still this cycle's, so a row another cycle took over
            // after this one deferred it keeps that cycle's claim. A batch is
            // one query with one bind variable per id, and SQLite refuses a
            // statement with too many of them.
            withContext(NonCancellable) {
                claimed.forEach { batch ->
                    runCatchingCancellable { outboxDao.release(batch.ids, batch.ownerId, batch.token) }
                        .onFailure { log.w(it) { "the outbox rows stay claimed: ${batch.ids}" } }
                }
            }
        }
    }

    /**
     * Processes the push plan produced by [planPush].
     *
     * The plan's [PushPlan.Ready.scope] is used as the authoritative owner of all
     * patches in this plan — it is captured at plan-building time and used throughout
     * response processing rather than re-reading the current scope.
     */
    @Suppress("TooGenericExceptionCaught") // a push may fail in many ways; the fatal ones must escape
    private suspend fun pushWithPlan(
        ready: PushPlan.Ready,
        session: Session,
    ): PhaseResult<PushSummary> {
        val pending = ready.pending
        val activeScope = ready.scope

        return try {
            val response = api.batchPush(ready.request)
            val counts = processResponses(response, pending, activeScope, session, ready.claimToken)
            PhaseResult.Ok(counts.toSummary())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only recoverable failures are converted. A fatal `Error` — an
            // `OutOfMemoryError`, a `StackOverflowError` — is not a transport
            // failure and must not become an ordinary failed push: it would be
            // reported, retried and shelved like a patch the server refused.
            // Such an error escapes this boundary and takes the process down,
            // which is the correct outcome for a fatal runtime failure.
            val error = e.toAppError()
            phases.pushFailed(error, pending.size)
            PhaseResult.Failed(error)
        }
    }

    /**
     * Handles the server's push response, updating the outbox and shadow store.
     * Returns the counts needed to build a [PushSummary].
     *
     * D1 (superseded): a `patch == null` lookup means the outbox row was removed
     * between plan-time and now — a local edit coalesced it. The server confirmed
     * `ok: true` but this device no longer has the patch.
     *
     * D2 (dead-letter scope): [activeScope] is the plan's scope, captured at
     * plan-building time. A re-read here would file dead-letters under the wrong owner.
     */
    private suspend fun processResponses(
        response: BatchPushResponse,
        pending: List<SyncOutboxEntity>,
        activeScope: SyncScope,
        session: Session,
        claimToken: String,
    ): PushCounts {
        // REQ-UA-018: is the account that authorised this request still the one
        // signed in? Compared by account, not by session.
        val requestedBy = session.accountIdOrNull
        val nowSignedInAs = authRepository.currentSession.value.accountIdOrNull

        if (requestedBy != nowSignedInAs) {
            log.e {
                "Push response discarded: requested under [$requestedBy], " +
                    "now [$nowSignedInAs]. ${pending.size} row(s) stay queued."
            }
            // The rows stay queued, and they go back onto the queue when the
            // cycle ends — see the `finally` in [push]. Releasing them here
            // would be wrong twice over: the next round of this cycle would
            // pick them up again and send them under the same stale session,
            // and the count of what the server answered would be lost.
            phases.recordPushResult(Result.success(PushSummary(0, 0, 0, discarded = response.results.size)))
            return PushCounts(succeeded = 0, failed = 0, lost = 0, superseded = 0, discarded = response.results.size)
        }

        // onBeforeResponseLoop: the seam for in-flight mutations. A local edit that
        // coalesced a pending row fires here — after the server confirmed the patch but
        // before this device processes the response. The D1 race.
        val mPending = pending.toMutableList()
        api.onBeforeResponseLoop(mPending, response)

        val patchesById =
            mPending
                .associate { it.patchId to StableJson.decodeFromString<DeltaPatch>(it.payload) }

        var succeeded = 0
        var failed = 0
        var lost = 0
        var superseded = 0

        response.results.forEach { result ->
            val patch = patchesById[result.patchId]

            when {
                // D1 — superseded: server confirmed the patch but the outbox row is gone.
                patch == null -> {
                    superseded++
                }

                // `lost` is checked before `ok` because the server reports a lost race
                // as `ok: true`. Branching on `ok` first is the original defect #203.
                result.ok && result.lost -> {
                    outboxDao.delete(result.patchId)
                    resolveLostRace(patch, scope = scopeOf(patch, pending, activeScope))
                    lost++
                }

                result.ok -> {
                    outboxDao.delete(result.patchId)
                    val settledScope = scopeOf(patch, pending, activeScope)
                    settleShadow(
                        patch,
                        applied = true,
                        scope = settledScope,
                        serverVersion = result.newVersion,
                    )
                    // The server holds this document now, and this patch carried the
                    // user's newer edit of it. A rejection of an *older* edit of the
                    // same document is therefore answered by the user's own action —
                    // the newer edit replaced it — and the record of the old refusal
                    // goes with it. Nothing else clears a rejection: a successful
                    // cycle on its own does not.
                    deadLetterDao.deleteRejectedForEntity(
                        settledScope.ownerId,
                        settledScope.profileId,
                        patch.entityType.key,
                        patch.entityId,
                    )
                    succeeded++
                }

                // The profile this patch belongs to is gone on the server, and the
                // server's tombstone is final: the id is never given back, so the
                // patch can never be delivered. Retrying it would ask the same
                // question and get the same answer, so the patch is set aside in the
                // dead letter store — visible to a human, not destroyed — instead of
                // being retried until the budget runs out.
                //
                // The change itself is the user's, and the profile it belongs to is
                // not there any more. What the device does with that is the product
                // question of #3550; what this does is stop the patch from haunting
                // the outbox forever.
                result.error == SyncProtocol.PROFILE_DELETED -> {
                    // A terminal refusal, filed the way every terminal refusal is
                    // filed: under the `reject:` key, in one transaction with the
                    // queue, and never offered to the server again. A plain-keyed
                    // shelf row would be **returnable** — the next reachable cycle
                    // would put it back on the queue and the server would refuse it
                    // again, for as long as the profile stays gone.
                    shelveTerminalRejection(result, patch, pending, activeScope, claimToken)
                    failed++
                }

                result.isRetriable -> {
                    // The row is NOT deleted here. A retriable failure defers the
                    // patch: `deferOrDeadLetter` updates it in place (attempts + 1,
                    // nextAttemptAt) or, once the attempts are exhausted, moves it to
                    // the dead-letter store and deletes it *there*.
                    //
                    // Deleting it here first made that update a no-op — `markFailed` is
                    // an UPDATE, not an upsert — so the patch vanished from the outbox
                    // with no retry and no dead letter. A user's edit was destroyed by
                    // a server that merely said "busy".
                    deferOrDeadLetter(
                        pending.firstOrNull { row ->
                            row.patchId == result.patchId
                        },
                        result,
                        claimToken,
                    )
                    failed++
                }

                else -> {
                    shelveTerminalRejection(result, patch, pending, activeScope, claimToken)
                    failed++
                }
            }
        }

        return PushCounts(succeeded, failed, lost, superseded, discarded = 0)
    }

    /**
     * Files a terminally rejected patch on the shelf, and releases the shadow marker
     * if there was nothing to keep.
     *
     * A terminal rejection: the server said this change will not be accepted as it
     * stands (`too_old`, `not_found`, `shadow_mismatch`, `too_large`,
     * `field_not_writable`, `row_unavailable`, `profile_deleted`). It is not retried — the same bytes
     * would be refused again — and it is not thrown away either: the payload, the
     * owner, the profile and the reason are filed on the shelf, where the user can
     * find the change and decide what to do with it. The row is not returned to the
     * queue by a later cycle; only the user's next edit of this document replaces it.
     * See ADR `2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent`.
     */
    private suspend fun shelveTerminalRejection(
        result: PatchResult,
        patch: DeltaPatch,
        pending: List<SyncOutboxEntity>,
        activeScope: SyncScope,
        claimToken: String,
    ) {
        val row = pending.firstOrNull { it.patchId == result.patchId }
        val shelved =
            row != null &&
                deadLetterDao.shelveRejected(
                    failed =
                        SyncDeadLetterEntity(
                            patchId = row.patchId,
                            ownerId = row.ownerId,
                            profileId = row.profileId,
                            entityId = row.entityId,
                            entityType = row.entityType,
                            payload = row.payload,
                            createdAt = row.createdAt,
                            failedAt = now(),
                            attempts = row.attempts + 1,
                            lastError = result.error,
                        ),
                    claimToken = claimToken,
                    outboxDao = outboxDao,
                    shadowDao = shadowDao,
                )
        if (!shelved) {
            // Nothing to keep: the row was already gone (a newer edit replaced it) or
            // the shelf refused it. The marker still has to go, so the next edit
            // re-diffs from what the server holds.
            outboxDao.delete(result.patchId)
            settleShadow(patch, applied = false, scope = scopeOf(patch, pending, activeScope))
        }
    }

    private data class PushCounts(
        val succeeded: Int,
        val failed: Int,
        val lost: Int,
        val superseded: Int,
        val discarded: Int,
    ) {
        /**
         * The summary of these counts.
         *
         * [PushSummary.processed] is the number of results this client acted upon,
         * so it is the sum of the four acted-upon buckets — **not** the number of
         * results the server sent. A discarded result is in neither: the server
         * answered, and the device declined to act on the answer.
         */
        fun toSummary() =
            PushSummary(
                processed = succeeded + failed + lost + superseded,
                succeeded = succeeded,
                failed = failed,
                lost = lost,
                superseded = superseded,
                discarded = discarded,
            )
    }

    /**
     * Assembles what to send, or reports why it could not be assembled.
     */
    @Suppress("ReturnCount")
    private suspend fun planPush(): Result<PushPlan?> {
        val nowMillis = now()

        // Read the scope FIRST — it is captured and used throughout response processing.
        // Re-reading would let a profile switch put this cycle's patches under one
        // profile and their shadow under another.
        val activeScope =
            phases
                .localStorage("sync.scope.read", "read the active sync scope") {
                    scopeProvider.current.first()
                }.getOrElse { error ->
                    phases.pushFailed(error.toAppError(), 0)
                    return Result.failure(error)
                }

        val pending =
            activeScope
                ?.let { s ->
                    phases.localStorage("sync.outbox.read", "read the pending changes") {
                        // Two scopes, one request. The active profile's rows and the
                        // account's rows — the profile documents, which belong to the
                        // account rather than to one of its profiles — travel together,
                        // and every patch says which scope its row lives in.
                        outboxDao.getPending(nowMillis, s.ownerId, s.profileId) +
                            outboxDao.getPendingAccountScope(nowMillis, s.ownerId)
                    }
                }?.getOrElse { error ->
                    phases.pushFailed(error.toAppError(), 0)
                    return Result.failure(error)
                }.orEmpty()

        val batched = pending.take(PUSH_BATCH_SIZE)
        if (batched.isEmpty()) return Result.success(null)

        val plan =
            phases
                .localStorage("sync.outbox.decode", "assemble the queued changes") {
                    val patches = batched.map { entity -> StableJson.decodeFromString<DeltaPatch>(entity.payload) }
                    val stableDeviceId = deviceIdProvider?.getOrInitStableDeviceId()
                    PushPlan.Ready(
                        scope = activeScope!!,
                        pending = batched,
                        patches = patches,
                        request =
                            BatchPushRequest(
                                deviceId = stableDeviceId ?: idGenerator.next(),
                                profileId = activeScope.profileId,
                                patches = patches,
                            ),
                        claimToken = idGenerator.next(),
                    )
                }.getOrElse { error ->
                    phases.pushFailed(error.toAppError(), batched.size)
                    return Result.failure(error.toAppError())
                }

        // The claim is taken here, after the payloads decoded: a plan that could
        // not be assembled has claimed nothing, so there is nothing to give
        // back. Claiming before the decode stranded up to a whole batch of the
        // user's edits on a payload nobody can read.
        //
        // A plan comes back only when the claim succeeded, so the caller always
        // knows which rows it holds — and a claim the caller does not know about
        // is a claim nobody gives back.
        phases
            .localStorage("sync.outbox.claim", "claim the pending patches for push") {
                outboxDao.claim(batched.map { it.patchId }, plan.scope.ownerId, plan.claimToken)
            }.getOrElse { error ->
                phases.pushFailed(error.toAppError(), batched.size)
                return Result.failure(error.toAppError())
            }

        return Result.success(plan)
    }

    /**
     * Backs a rejected patch off, or gives up on it.
     *
     * @param entity  the outbox row. May be null if it was already removed (superseded).
     * @param result  the server's decision on this patch.
     */
    private suspend fun deferOrDeadLetter(
        entity: SyncOutboxEntity?,
        result: PatchResult,
        claimToken: String?,
    ) {
        if (entity == null) return

        val attempts = (outboxDao.attemptsOf(entity.patchId) ?: entity.attempts) + 1
        val reason = result.error ?: "Unknown error"

        if (retryPolicy.isExhausted(attempts)) {
            val moved =
                deadLetterDao.shelveOutbound(
                    failed =
                        SyncDeadLetterEntity(
                            patchId = entity.patchId,
                            ownerId = entity.ownerId,
                            profileId = entity.profileId,
                            entityId = entity.entityId,
                            entityType = entity.entityType,
                            payload = entity.payload,
                            createdAt = entity.createdAt,
                            failedAt = now(),
                            attempts = attempts,
                            lastError = reason,
                        ),
                    claimToken = claimToken,
                    outboxDao = outboxDao,
                    shadowDao = shadowDao,
                )
            if (moved) {
                log.e {
                    "Patch ${entity.patchId} failed $attempts times; moved to the dead letter store [error=$reason]"
                }
            }
            return
        }

        val delay = retryPolicy.delayFor(attempts)
        outboxDao.markFailed(
            id = entity.patchId,
            error = reason,
            nextAttemptAt = now() + delay,
            claimToken = claimToken,
        )
        log.w { "Patch ${entity.patchId} failed (attempt $attempts); retrying in ${delay}ms" }
    }

    /**
     * Returns the row to the state the server holds, and drops the marker that would
     * otherwise re-send the edit that lost.
     *
     * ## Where the server's state comes from
     *
     * `PatchResult.serverState` is never populated by the server. The state this
     * device already has is the shadow's `confirmedJson` — the server's last known state.
     */
    private suspend fun resolveLostRace(
        patch: DeltaPatch,
        scope: SyncScope,
    ) {
        val typeKey = patch.entityType.key
        val confirmed =
            shadowDao
                .get(scope.ownerId, scope.profileId, typeKey, patch.entityId)
                ?.confirmedJson

        val reverted =
            confirmed?.let { document ->
                runCatchingCancellable {
                    val json = StableJson.parseToJsonElement(document).jsonObject
                    writerProvider().upsert(patch.entityType, json)
                }.onFailure { e ->
                    log.e(e) {
                        "Patch ${patch.patchId} lost its race and the row could not be " +
                            "returned to the server's state; the edit is left un-sent"
                    }
                }.isSuccess
            } ?: true

        if (reverted) {
            settleShadow(patch, applied = false, scope = scope)
        }
    }

    /**
     * The scope one patch's row lives in.
     *
     * The row is the authority: the outbox holds the scope each patch was queued
     * under, and that is where the shadow of the row was written. The patch's own
     * `profileId` is the second answer — it says the same thing, and it is what the
     * server reads — and the plan's scope is the last resort, for a patch whose row
     * is gone already.
     *
     * The plan's scope alone would be wrong: one request carries the active profile's
     * rows **and** the account's, and a profile document's shadow lives in the account
     * scope. Settling it under the plan's scope would release a marker that was never
     * written, and leave the real one behind.
     */
    private fun scopeOf(
        patch: DeltaPatch,
        pending: List<SyncOutboxEntity>,
        planScope: SyncScope,
    ): SyncScope {
        val row = pending.firstOrNull { it.patchId == patch.patchId }
        val ownerId = row?.ownerId ?: planScope.ownerId
        // An empty profile id is the account scope, and it is a value rather than an
        // absence: `?:` would take the plan's scope for a row that has no profile.
        val profileId = row?.profileId ?: patch.profileId ?: planScope.profileId
        return SyncScope(ownerId = ownerId, profileId = profileId)
    }

    private suspend fun settleShadow(
        patch: DeltaPatch,
        applied: Boolean,
        scope: SyncScope,
        serverVersion: Long? = null,
    ) {
        val typeKey = patch.entityType.key
        if (applied) {
            shadowDao.confirm(
                ownerId = scope.ownerId,
                profileId = scope.profileId,
                entityType = typeKey,
                entityId = patch.entityId,
                patchId = patch.patchId,
                json =
                    shadowDao
                        .get(scope.ownerId, scope.profileId, typeKey, patch.entityId)
                        ?.inFlightJson ?: return,
                serverVersion = serverVersion,
            )
        } else {
            shadowDao.release(
                ownerId = scope.ownerId,
                profileId = scope.profileId,
                entityType = typeKey,
                entityId = patch.entityId,
                patchId = patch.patchId,
            )
        }
    }
}

/** Sealed family of [PushPlan] outcomes. */
private sealed class PushPlan {
    /**
     * A plan with patches to send.
     *
     * The [scope] is non-null and was validated at plan-building time. It is the
     * authoritative owner of all patches in this plan and is used throughout response
     * processing rather than re-reading the current scope.
     *
     * The [claimToken] is the token the batch was claimed under, and it is the guard
     * that gives the claim back: the release clears a row only where the claim
     * is still this one, so a row another cycle took over is left alone.
     */
    data class Ready(
        val scope: SyncScope,
        val pending: List<SyncOutboxEntity>,
        val patches: List<DeltaPatch>,
        val request: BatchPushRequest,
        val claimToken: String,
    ) : PushPlan() {
        init {
            require(scope.profileId.isNotBlank()) {
                "PushPlan.Ready requires a non-blank profileId"
            }
        }
    }

    /** Nothing to push — the queue is empty. */
    data object Empty : PushPlan()
}

/**
 * A batch of outbox rows one push cycle claimed, and everything needed to give the
 * claim back.
 *
 * The owner is part of the claim rather than something the release looks up: the
 * account can change under a cycle, and a release that followed the current scope
 * would find no rows to give back — leaving the user's edits claimed for good.
 */
private data class ClaimedBatch(val ids: List<String>, val ownerId: String, val token: String)
