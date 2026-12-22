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
    internal suspend fun push(): PhaseResult<PushSummary> {
        val session = authRepository.currentSession.value
        val signedIn = session is Session.SignedIn
        if (signedIn) phases.setPushStatus(isPushing = true)

        if (!signedIn) {
            phases.setPushStatus(isPushing = false)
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
            phases.setPushStatus(isPushing = false)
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
        } catch (e: Throwable) {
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
                    settleShadow(
                        patch,
                        applied = true,
                        scope = scopeOf(patch, pending, activeScope),
                        serverVersion = result.newVersion,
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
                    val entity = pending.firstOrNull { row -> row.patchId == result.patchId }
                    if (entity != null) {
                        deadLetter(entity, reason = SyncProtocol.PROFILE_DELETED)
                    }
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
                    outboxDao.delete(result.patchId)
                    settleShadow(patch, applied = false, scope = scopeOf(patch, pending, activeScope))
                    failed++
                }
            }
        }

        return PushCounts(succeeded, failed, lost, superseded, discarded = 0)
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
            deadLetter(entity, reason = reason, attempts = attempts)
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
     * Sets a patch aside, without destroying it.
     *
     * The patch is moved to the dead letter store, where a human can see it, and
     * its in-flight shadow marker is released so the confirmed state stays at what
     * the server really has.
     *
     * The shadow is released under the **row's** scope, not under the plan's. One
     * request carries two scopes — the active profile's rows and the account's — and
     * the plan's scope names only the first. A profile document's shadow lives in the
     * account scope, and releasing it under the profile would leave a marker nothing
     * ever clears.
     *
     * ## The order of the move
     *
     * The shelf, then the marker, then the queue. The three stores are not one
     * transaction, so the order is what makes the move safe: nothing is given
     * up before the patch has been put somewhere durable. See the comment on
     * the shelf's write below.
     */
    private suspend fun deadLetter(
        entity: SyncOutboxEntity,
        reason: String,
        attempts: Int? = null,
    ) {
        // Read here rather than in the default value: a default argument may not
        // call a suspend function, and the count is a read of the row's own state.
        val shelvedAfter = attempts ?: (outboxDao.attemptsOf(entity.patchId) ?: entity.attempts) + 1
        val patch = StableJson.decodeFromString<DeltaPatch>(entity.payload)

        // The scope the patch belongs to.
        //
        // A patch that says nothing about its scope is a patch that was queued
        // before the scope was a field of the patch, and the outbox row is the
        // only thing left that says which profile it was queued under. The
        // shelf keeps the payload as it is, so without this the profile would be
        // lost with it -- and a shelved patch that no longer says which profile
        // it belongs to cannot be put back where it came from.
        //
        // The row's own profile, not the profile that happens to be active: the
        // patch is set aside because of what happened to it, so it stays that
        // patch's.
        val scoped = if (patch.profileId == null) patch.copy(profileId = entity.profileId) else patch

        // The shelf first, the marker second, the queue third.
        //
        // The order is the whole guarantee. The move touches three stores, and
        // they are not one transaction: what makes it safe is that nothing is
        // given up before the patch has been put somewhere durable.
        //
        // The shelf is that durable place, so the write goes first. The marker
        // is released after it, because a released marker says the confirmed
        // state is what the server holds and nothing is queued -- and that is
        // only true once the patch is on the shelf rather than in the queue. A
        // marker released before the write leaves the local sync state half
        // changed when the write fails: the queue still holds the patch, the
        // shelf does not, and the marker says there is nothing in flight.
        //
        // The queue is given up last, for the same reason: until the shelf holds
        // the patch, the queue is the only copy of the user's work, and it must
        // not be emptied. A failure between the two leaves the patch on both
        // sides, and the next cycle shelves it again -- the shelf's insert is
        // keyed by the patch id, so the repeat lands on the same row rather than
        // a second one.
        deadLetterDao.insert(
            SyncDeadLetterEntity(
                patchId = entity.patchId,
                // Carried from the row being shelved, not re-read from scope:
                // the patch is set aside because of what happened to it, so it
                // stays that patch's. A profile that moved in between must not
                // file it under the wrong account.
                ownerId = entity.ownerId,
                entityId = entity.entityId,
                entityType = entity.entityType,
                // The payload as it was, unless the patch had no scope of its
                // own: then it is the payload with the scope filled in, so the
                // shelf keeps what the patch belonged to.
                payload =
                    if (scoped == patch) {
                        entity.payload
                    } else {
                        StableJson.encodeToString(scoped)
                    },
                createdAt = entity.createdAt,
                failedAt = now(),
                attempts = shelvedAfter,
                lastError = reason,
            ),
        )
        shadowDao.release(
            ownerId = entity.ownerId,
            profileId = entity.profileId,
            entityType = scoped.entityType.key,
            entityId = scoped.entityId,
            patchId = scoped.patchId,
        )
        outboxDao.delete(entity.patchId)
        log.e {
            "Patch ${entity.patchId} failed $shelvedAfter times; moved to the dead letter " +
                "store [error=$reason]"
        }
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
