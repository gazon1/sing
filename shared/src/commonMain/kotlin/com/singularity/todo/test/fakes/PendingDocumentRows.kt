package com.singularity.todo.test.fakes

import com.singularity.todo.core.sync.PendingSyncDocumentRow
import com.singularity.todo.core.sync.SyncDeadLetterEntity
import com.singularity.todo.core.sync.SyncOutboxEntity

/** The grouped queue/shelf rows that the real Room query returns. */
internal fun pendingDocumentRows(
    ownerId: String,
    queued: Collection<SyncOutboxEntity>,
    shelved: Collection<SyncDeadLetterEntity>,
): List<PendingSyncDocumentRow> {
    val rows =
        queued.filter { it.ownerId == ownerId }.map {
            // A queued row is waiting, not refused. `last_error` is the record of the
            // last attempt; the row stays on the queue and is sent again.
            PendingSyncDocumentRow(it.profileId, it.entityType, it.entityId, false)
        } +
            shelved
                .filter {
                    it.ownerId == ownerId &&
                        !it.patchId.startsWith(
                            SyncDeadLetterEntity.INBOUND_PREFIX,
                        )
                }.map {
                    // Only a terminally refused row is a refusal. The rest is
                    // returnable work whose retry budget ran out.
                    PendingSyncDocumentRow(
                        it.profileId,
                        it.entityType,
                        it.entityId,
                        it.patchId.startsWith(SyncDeadLetterEntity.REJECTED_PREFIX),
                    )
                }
    return rows.groupBy { Triple(it.profileId, it.entityType, it.entityId) }.values.map { changes ->
        changes.first().copy(rejected = changes.any { it.rejected })
    }
}
