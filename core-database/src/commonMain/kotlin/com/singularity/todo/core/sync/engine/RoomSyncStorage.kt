package com.singularity.todo.core.sync.engine

import androidx.room3.withWriteTransaction
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncShadowEntity
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncStorage

/**
 * The Room adapter of the published Sync Engine storage ports.
 *
 * ## What this is
 *
 * The contract is the reusable vocabulary: it says what a push cycle may ask of the
 * consumer's storage and what a pull may ask of it, and it says nothing about Room,
 * about tables or about transactions. This class is the consumer's side of that
 * vocabulary — the same database, the same tables, the same transactions the app
 * already uses — expressed in the contract's types.
 *
 * ## The three rules every method here follows
 *
 * 1. **The lease is verified at the write boundary.** The check is a read of the
 *    incarnation rows taken inside the same transaction as the write it guards. A check
 *    outside the transaction would leave a window in which the profile is deleted and
 *    the write lands anyway, which is exactly the case the lease exists for.
 * 2. **Every read and every write is scoped.** The outbox, the shadow and the shelf
 *    hold several accounts' work at once, and a query that does not name the owner
 *    reads or writes another account's rows. The account scope — the empty profile —
 *    is a scope like any other and is filtered like any other.
 * 3. **The original scope of a record survives.** A patch is recorded under the scope it
 *    was queued in, and it is settled, released and shelved under that scope, not under
 *    the scope that happens to be active.
 *
 * ## What this class deliberately does not do
 *
 * It does not know how a document maps to a field, how the server is reached, or who is
 * signed in. The document-to-scope mapping is handed in as a resolver; the transport is
 * somebody else's port.
 *
 * @param database the app's database — the same instance the app writes through.
 * @param leases the issuer that mints and verifies the lease of a scope.
 * @param documentScopes the resolver that says which scope a document belongs to.
 */
class RoomSyncStorage(
    private val database: AppDatabase,
    private val leases: SyncScopeLeaseIssuer,
    private val documentScopes: SyncDocumentScopeResolver = SyncDocumentScopeResolver.PullScope,
) : SyncStorage {
    private val outboxDao get() = database.syncOutboxDao()

    private val shadowDao get() = database.syncShadowDao()

    private val deadLetterDao get() = database.syncDeadLetterDao()

    /**
     * Writes the outbox row and the shadow marker of one patch in one transaction.
     *
     * The two rows are one fact: the row says what has to be sent, the marker says what
     * the server will hold once it is sent. A failure between them leaves a queue row
     * whose base nobody knows — the next diff is taken against a shadow that does not
     * exist — or a marker for a patch that is not queued, and the guard that protects
     * the marker from a stale response then refuses every settlement of it.
     *
     * The transaction is the app's own: a call inside a [com.singularity.todo.core.database.UnitOfWork]
     * joins that transaction rather than opening a second one, so the entity write, the
     * outbox row and the marker commit together.
     */
    override suspend fun enqueueWithShadow(
        outbox: SyncOutboxRecord,
        shadow: SyncShadowRecord,
    ) {
        database.withWriteTransaction {
            outboxDao.insert(
                SyncOutboxEntity(
                    patchId = outbox.patch.patchId,
                    ownerId = outbox.scope.ownerId,
                    profileId = outbox.scope.profileId,
                    entityId = outbox.patch.documentId,
                    entityType = outbox.patch.documentType,
                    payload = SyncEngineCodec.encodePatch(outbox.patch),
                    createdAt = outbox.createdAtEpochMillis,
                    attempts = outbox.attempt,
                ),
            )
            shadowDao.upsert(
                SyncShadowEntity(
                    ownerId = shadow.scope.ownerId,
                    profileId = shadow.scope.profileId,
                    entityType = shadow.documentType,
                    entityId = shadow.documentId,
                    confirmedJson = SyncEngineCodec.encodeFields(shadow.confirmedFields),
                    inFlightJson = shadow.inFlightFields?.let { SyncEngineCodec.encodeFields(it) },
                    inFlightPatchId = shadow.inFlightPatchId,
                    serverVersion = shadow.confirmedVersion ?: 0,
                ),
            )
        }
    }

    /**
     * Claims the pending rows of the cycle's scope, and of the account scope when the
     * cycle asks for it.
     *
     * The claim is what makes a batch safe to send: the rows are marked as taken, so a
     * second cycle does not send them again, and the claim token names the lease that
     * took them, so a release gives back only the claims of that lease.
     *
     * A stale lease claims nothing at all. The claim and the read are one transaction,
     * so two cycles cannot both take the same row.
     */
    override suspend fun claimOutbox(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
        lease: SyncScopeLease,
    ): List<SyncOutboxRecord> =
        database.withWriteTransaction {
            val ours = leases.requireLive(scope, lease) ?: return@withWriteTransaction emptyList()
            val candidates = candidatesFor(scope, limit, nowEpochMillis, includeSameOwnerAccountScope)
            if (candidates.isEmpty()) return@withWriteTransaction emptyList()
            val ids = candidates.map { it.patchId }.toSet()
            outboxDao.claim(ids.toList(), scope.ownerId, ours.claimToken)
            val claimed = outboxDao.getClaimed(scope.ownerId, ours.claimToken).filter { it.patchId in ids }
            val records = mutableListOf<SyncOutboxRecord>()
            for (row in claimed) {
                val record = row.toRecord()
                if (record == null) {
                    // A row this adapter did not write: the app's own payload, or a row
                    // that was written by a build with another format. It is not ours to
                    // send, and it is not ours to keep claimed.
                    outboxDao.release(listOf(row.patchId), row.ownerId, ours.claimToken)
                } else {
                    records += record
                }
            }
            records
        }

    /**
     * Settles the outcomes of one push batch.
     *
     * Every outcome is settled on its own and on its own terms: the marker the shadow
     * carries has to be the marker the outcome names, the record has to be the record
     * that was claimed, and the record's scope has to be the scope it was recorded in.
     * A mismatch skips that outcome and changes nothing — an older response can neither
     * confirm nor clear a newer in-flight patch.
     *
     * The whole batch is settled in one transaction, under one lease: a batch that was
     * half settled is a batch whose retry budget was half spent.
     */
    override suspend fun settlePushOutcomes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        expectedInFlightMarkers: Map<String, SyncInFlightMarker>,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        if (outcomes.isEmpty()) return
        database.withWriteTransaction {
            val ours = leases.requireLive(scope, lease) ?: return@withWriteTransaction
            val recordScopeOf = resolveRecordScopes(scope, outcomes, recordScopes) ?: return@withWriteTransaction
            for (outcome in outcomes) {
                val recordScope = recordScopeOf[outcome.patchId] ?: continue
                val marker = expectedInFlightMarkers[outcome.patchId] ?: continue
                if (!leases.isLive(recordScope, ours)) return@withWriteTransaction
                val row =
                    outboxDao.getByPatchIdInScope(
                        outcome.patchId,
                        recordScope.ownerId,
                        recordScope.profileId,
                    ) ?: continue
                val shadow =
                    shadowDao.get(
                        recordScope.ownerId,
                        recordScope.profileId,
                        row.entityType,
                        row.entityId,
                    ) ?: continue
                if (shadow.inFlightPatchId != marker.value) continue
                settleOne(outcome, row, shadow, ours)
            }
        }
    }

    /**
     * Gives the claims of this lease back to the queue.
     *
     * A release must not lose the operation: the row stays, the patch id stays, and
     * only the claim is given back. And it must not touch a claim of another lease —
     * a claim of a recreated scope carries another token and is left alone.
     */
    override suspend fun releaseClaims(
        scope: SyncScope,
        recordScopes: Map<String, SyncScope>,
        lease: SyncScopeLease,
    ) {
        if (recordScopes.isEmpty()) return
        database.withWriteTransaction {
            val ours = leases.requireLive(scope, lease) ?: return@withWriteTransaction
            for ((patchId, recordScope) in recordScopes) {
                if (!leases.isLive(recordScope, ours)) continue
                outboxDao.release(listOf(patchId), recordScope.ownerId, ours.claimToken)
            }
        }
    }

    /**
     * The shadow of one document, or null when there is none.
     *
     * A missing shadow is the answer the engine needs: the document has no confirmed
     * version and no in-flight marker, so the next diff is taken against an empty base
     * and the next settlement cannot match a marker that is not there.
     */
    override suspend fun loadShadow(
        scope: SyncScope,
        documentType: String,
        documentId: String,
    ): SyncShadowRecord? {
        val row = shadowDao.get(scope.ownerId, scope.profileId, documentType, documentId) ?: return null
        return row.toShadowRecord()
    }

    /**
     * Confirms the state the server holds for one pulled document.
     *
     * The whole operation is one transaction: the lease is verified, the shadow is read,
     * the confirmed state is written, and the outcome is decided — all of it inside the
     * transaction, so a confirmation cannot be reported for a write that did not happen
     * and cannot land after the scope it belongs to is gone.
     */
    override suspend fun confirmPulledDocument(
        scope: SyncScope,
        confirmation: SyncShadowConfirmation,
        lease: SyncScopeLease,
    ): SyncShadowConfirmationOutcome =
        database.withWriteTransaction {
            val ours =
                leases.requireLive(scope, lease) ?: return@withWriteTransaction SyncShadowConfirmationOutcome.ScopeGone
            val target = documentScopes.resolve(scope, confirmation.documentType)
            // The scope the shadow lives in has to be live as well: an account-scoped
            // document is confirmed in the account scope, and that scope can be gone while
            // the pull's own scope is not.
            if (!leases.isLive(target, ours)) return@withWriteTransaction SyncShadowConfirmationOutcome.ScopeGone
            writeConfirmedState(target, confirmation)
        }

    /**
     * Shelves one dead letter.
     *
     * The outbound kinds move a patch from the queue to the shelf: the row is written,
     * the marker is released and the claim is given back, in one transaction, and only
     * when the outbox record, the shadow and the in-flight marker all still say what
     * the record says they say. The inbound kind writes a row and touches nothing else:
     * an event this device could not read is not an outbound operation, and the two
     * identifier spaces are unrelated.
     */
    override suspend fun shelve(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        lease: SyncScopeLease,
    ): Boolean =
        database.withWriteTransaction {
            val ours = leases.requireLive(scope, lease) ?: return@withWriteTransaction false
            if (record.kind == DeadLetterKind.UNREADABLE_INBOUND) {
                shelveInbound(record)
            } else {
                shelveOutbound(scope, record, ours)
            }
        }

    /**
     * The rows a cycle may claim: the scope's own rows first, then the account scope's.
     *
     * The account scope's rows come second and only when the cycle asks for them: a
     * mixed batch is one batch, and the account's rows are the tail of it. The rows of
     * other accounts and the other profiles of this account are never in the list.
     */
    private suspend fun candidatesFor(
        scope: SyncScope,
        limit: Int,
        nowEpochMillis: Long,
        includeSameOwnerAccountScope: Boolean,
    ): List<SyncOutboxEntity> {
        val rows = mutableListOf<SyncOutboxEntity>()
        rows += outboxDao.getPending(nowEpochMillis, scope.ownerId, scope.profileId)
        if (includeSameOwnerAccountScope) {
            rows += outboxDao.getPendingAccountScope(nowEpochMillis, scope.ownerId)
        }
        return rows.take(limit)
    }

    /**
     * The scope every outcome names, or null when the mapping is not usable.
     *
     * An outcome without a scope, or a scope that is neither the cycle's scope nor the
     * account scope of the same account, is not settled at all: the mapping is the
     * engine's answer about where a record was recorded, and a mapping that does not
     * answer it cannot be used to find the record.
     */
    private fun resolveRecordScopes(
        scope: SyncScope,
        outcomes: List<PushOutcome>,
        recordScopes: Map<String, SyncScope>,
    ): Map<String, SyncScope>? {
        val resolved = mutableMapOf<String, SyncScope>()
        for (outcome in outcomes) {
            val recordScope = recordScopes[outcome.patchId] ?: return null
            if (!isScopeOfCycle(scope, recordScope)) return null
            resolved[outcome.patchId] = recordScope
        }
        return resolved
    }

    /** Whether [recordScope] is the cycle's scope or the account scope of its owner. */
    private fun isScopeOfCycle(
        scope: SyncScope,
        recordScope: SyncScope,
    ): Boolean =
        recordScope.ownerId == scope.ownerId &&
            (recordScope.profileId == scope.profileId || recordScope.profileId.isEmpty())

    /** Settles one outcome whose record and marker were matched. */
    private suspend fun settleOne(
        outcome: PushOutcome,
        row: SyncOutboxEntity,
        shadow: SyncShadowEntity,
        ours: RoomSyncScopeLease,
    ) {
        when (outcome) {
            is PushOutcome.Accepted -> settleAccepted(row, shadow, outcome.serverVersion)
            is PushOutcome.Conflict -> settleConflict(row, ours)
            is PushOutcome.RetryableFailure -> settleRetryable(row, ours)
            is PushOutcome.DeliveryUnknown -> settleRetryable(row, ours)
            is PushOutcome.TerminalRejected -> shelveRejected(row, outcome, ours)
        }
    }

    /**
     * The server holds the patch: the row goes, and the pending state becomes the
     * confirmed state.
     *
     * The promotion is guarded on the in-flight marker, so a response for a patch that
     * has been superseded cannot promote an older state over a newer one.
     */
    private suspend fun settleAccepted(
        row: SyncOutboxEntity,
        shadow: SyncShadowEntity,
        serverVersion: Long?,
    ) {
        shadowDao.confirm(
            ownerId = row.ownerId,
            profileId = row.profileId,
            entityType = row.entityType,
            entityId = row.entityId,
            patchId = row.patchId,
            json = shadow.inFlightJson ?: shadow.confirmedJson,
            serverVersion = serverVersion,
        )
        outboxDao.deleteInScope(row.patchId, row.ownerId, row.profileId)
    }

    /**
     * The patch lost a race: it keeps its identity, and it is offered again.
     *
     * The retry budget is not spent by a lost race — the server did not refuse the
     * change, it accepted somebody else's — so the attempt count stays where it was and
     * the claim is given back.
     */
    private suspend fun settleConflict(
        row: SyncOutboxEntity,
        ours: RoomSyncScopeLease,
    ) {
        outboxDao.release(listOf(row.patchId), row.ownerId, ours.claimToken)
    }

    /**
     * The delivery failed or is unknown: the patch keeps its identity and its budget
     * grows by one attempt.
     */
    private suspend fun settleRetryable(
        row: SyncOutboxEntity,
        ours: RoomSyncScopeLease,
    ) {
        outboxDao.bumpAttempt(row.patchId, row.ownerId, row.profileId, ours.claimToken)
    }

    /**
     * Writes the confirmed state of a pulled document.
     *
     * A shadow that already holds a newer confirmed version is left alone: an old pull
     * must not overwrite a newer confirmed state, and the write is conditional on the
     * stored version so that the check and the write cannot come apart.
     */
    private suspend fun writeConfirmedState(
        target: SyncScope,
        confirmation: SyncShadowConfirmation,
    ): SyncShadowConfirmationOutcome {
        val json = SyncEngineCodec.encodeFields(confirmation.confirmedFields)
        val updated =
            shadowDao.confirmPulled(
                ownerId = target.ownerId,
                profileId = target.profileId,
                entityType = confirmation.documentType,
                entityId = confirmation.documentId,
                json = json,
                version = confirmation.confirmedVersion,
            )
        if (updated > 0) return SyncShadowConfirmationOutcome.Confirmed
        val current =
            shadowDao.get(
                target.ownerId,
                target.profileId,
                confirmation.documentType,
                confirmation.documentId,
            )
        // A shadow that is there and was not updated holds a newer confirmed version.
        if (current != null) return SyncShadowConfirmationOutcome.Superseded
        // No shadow yet: a document this device never pushed has none until the server
        // holds it, so the row is created with the confirmed state and nothing else.
        val inserted =
            shadowDao.insertIfAbsent(
                SyncShadowEntity(
                    ownerId = target.ownerId,
                    profileId = target.profileId,
                    entityType = confirmation.documentType,
                    entityId = confirmation.documentId,
                    confirmedJson = json,
                    serverVersion = confirmation.confirmedVersion,
                ),
            )
        if (inserted >= 0) return SyncShadowConfirmationOutcome.Confirmed
        // Another writer created the row between the read and the insert: its version
        // decides, and ours is written over it only when it is the newer one.
        return settleRacedInsert(target, confirmation, json)
    }

    /** The second half of a confirmation that raced another writer's insert. */
    private suspend fun settleRacedInsert(
        target: SyncScope,
        confirmation: SyncShadowConfirmation,
        json: String,
    ): SyncShadowConfirmationOutcome {
        val current =
            shadowDao.get(
                target.ownerId,
                target.profileId,
                confirmation.documentType,
                confirmation.documentId,
            )
        if (current != null && current.serverVersion > confirmation.confirmedVersion) {
            return SyncShadowConfirmationOutcome.Superseded
        }
        val updated =
            shadowDao.confirmPulled(
                ownerId = target.ownerId,
                profileId = target.profileId,
                entityType = confirmation.documentType,
                entityId = confirmation.documentId,
                json = json,
                version = confirmation.confirmedVersion,
            )
        return if (updated > 0) SyncShadowConfirmationOutcome.Confirmed else SyncShadowConfirmationOutcome.Superseded
    }

    /**
     * Shelves an event this device could not read.
     *
     * The row is written and the shelf is trimmed around it, in one transaction. No
     * outbox row is looked up and no shadow is touched: the two identifier spaces are
     * unrelated, and an inbound event has no outbound operation to release.
     */
    private suspend fun shelveInbound(record: SyncDeadLetterRecord): Boolean {
        val key =
            SyncDeadLetterEntity.corruptEventId(
                ownerId = record.scope.ownerId,
                profileId = record.scope.profileId,
                lsn = record.documentVersion ?: 0,
                entityType = record.documentType,
                entityId = record.documentId,
            )
        val row =
            SyncDeadLetterEntity(
                patchId = key,
                ownerId = record.scope.ownerId,
                profileId = record.scope.profileId,
                entityId = record.documentId,
                entityType = record.documentType,
                payload = record.payload?.let { SyncEngineCodec.encodeValue(it) } ?: "",
                createdAt = record.createdAtEpochMillis,
                failedAt = record.createdAtEpochMillis,
                attempts = record.attempts,
                lastError = record.reasonCode,
            )
        return deadLetterDao.shelveInboundAndTrim(row, INBOUND_SHELF_KEEP)
    }

    /**
     * Moves a patch from the queue to the shelf.
     *
     * The outbox record, the shadow and the in-flight marker have to agree with the
     * record before anything is written: a dead letter for a patch that is not the one
     * that failed would take somebody else's work off the queue.
     */
    private suspend fun shelveOutbound(
        scope: SyncScope,
        record: SyncDeadLetterRecord,
        ours: RoomSyncScopeLease,
    ): Boolean {
        if (!isScopeOfCycle(scope, record.scope)) return false
        val queued =
            outboxDao.getByPatchIdInScope(
                record.operationId,
                record.scope.ownerId,
                record.scope.profileId,
            ) ?: return false
        val shadow =
            shadowDao.get(
                record.scope.ownerId,
                record.scope.profileId,
                queued.entityType,
                queued.entityId,
            ) ?: return false
        if (shadow.inFlightPatchId != record.operationId) return false
        val failed = queued.toDeadLetter(record)
        return deadLetterDao.shelveOutbound(failed, ours.claimToken, outboxDao, shadowDao)
    }

    /**
     * Files a patch the server refused for good.
     *
     * The refusal is kept and never returned to the queue: the same bytes would be
     * refused again, and the user decides what happens to the change.
     */
    private suspend fun shelveRejected(
        row: SyncOutboxEntity,
        outcome: PushOutcome.TerminalRejected,
        ours: RoomSyncScopeLease,
    ): Boolean {
        val failed =
            row.toDeadLetter(
                SyncDeadLetterRecord(
                    scope = SyncScope(row.ownerId, row.profileId),
                    operationId = row.patchId,
                    kind = DeadLetterKind.TERMINAL_OUTBOUND_REJECTION,
                    reasonCode = outcome.reasonCode,
                    createdAtEpochMillis = row.createdAt,
                    documentType = row.entityType,
                    documentId = row.entityId,
                    attempts = row.attempts + 1,
                ),
            )
        return deadLetterDao.shelveRejected(failed, ours.claimToken, outboxDao, shadowDao)
    }

    /** The outbox row as the contract's record, or null when the payload is not ours. */
    private fun SyncOutboxEntity.toRecord(): SyncOutboxRecord? {
        val patch = SyncEngineCodec.decodePatch(payload) ?: return null
        return SyncOutboxRecord(
            scope = SyncScope(ownerId, profileId),
            patch = patch,
            createdAtEpochMillis = createdAt,
            attempt = attempts,
        )
    }

    /** The shadow row as the contract's record. */
    private fun SyncShadowEntity.toShadowRecord(): SyncShadowRecord =
        SyncShadowRecord(
            scope = SyncScope(ownerId, profileId),
            documentType = entityType,
            documentId = entityId,
            confirmedVersion = serverVersion.takeIf { it > 0 },
            confirmedFields = SyncEngineCodec.decodeFields(confirmedJson) ?: emptyMap(),
            inFlightPatchId = inFlightPatchId,
            inFlightFields = SyncEngineCodec.decodeFields(inFlightJson),
        )

    /** The outbox row as the shelf's row. */
    private fun SyncOutboxEntity.toDeadLetter(record: SyncDeadLetterRecord): SyncDeadLetterEntity =
        SyncDeadLetterEntity(
            patchId = record.operationId,
            ownerId = ownerId,
            profileId = profileId,
            entityId = entityId,
            entityType = entityType,
            payload = payload,
            createdAt = record.createdAtEpochMillis,
            failedAt = record.createdAtEpochMillis,
            attempts = record.attempts,
            lastError = record.reasonCode,
        )

    private companion object {
        /** How many inbound rows the shelf keeps per account. */
        const val INBOUND_SHELF_KEEP: Int = 50
    }
}
