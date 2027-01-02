package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity
import com.singularity.todo.core.sync.SyncShadowEntity
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncScope

/**
 * What happens to a row after the server has answered.
 *
 * ## Why this is its own class
 *
 * The port implementation is about the *contract* — which scope, which lease, which
 * transaction. This class is about the *consequences*: the row that leaves the queue,
 * the marker that becomes the confirmed state, the attempt that is spent, the record
 * that goes to the shelf. Those are four different endings of one push, and each of
 * them has its own guard; keeping them together is what makes the guard readable.
 *
 * Every method here runs inside the transaction the caller opened — the caller holds
 * the lease, and a write that left the transaction would write against a scope that
 * may already be gone.
 */
internal class RoomSyncSettlement(private val database: AppDatabase) {
    private val outboxDao get() = database.syncOutboxDao()

    private val shadowDao get() = database.syncShadowDao()

    private val deadLetterDao get() = database.syncDeadLetterDao()

    /** Settles one outcome whose record and marker were matched. */
    suspend fun settle(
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
     * Shelves an event this device could not read.
     *
     * The row is written and the shelf is trimmed around it, in one transaction. No
     * outbox row is looked up and no shadow is touched: the two identifier spaces are
     * unrelated, and an inbound event has no outbound operation to release.
     */
    suspend fun shelveInbound(record: SyncDeadLetterRecord): Boolean {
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
                payload = record.payload?.let { SyncEngineCodec.encodeValue(it) }.orEmpty(),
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
    suspend fun shelveOutbound(
        record: SyncDeadLetterRecord,
        ours: RoomSyncScopeLease,
    ): Boolean {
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
        if (shadow.serverVersion > 0 && (serverVersion == null || serverVersion <= shadow.serverVersion)) {
            // A cached response can settle delivery after Pull has confirmed that revision or a later one.
            shadowDao.release(row.ownerId, row.profileId, row.entityType, row.entityId, row.patchId)
        } else {
            shadowDao.confirm(
                ownerId = row.ownerId,
                profileId = row.profileId,
                entityType = row.entityType,
                entityId = row.entityId,
                patchId = row.patchId,
                json = shadow.inFlightJson ?: shadow.confirmedJson,
                serverVersion = serverVersion,
            )
        }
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
