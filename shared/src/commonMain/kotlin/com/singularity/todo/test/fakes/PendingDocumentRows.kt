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
            PendingSyncDocumentRow(it.profileId, it.entityType, it.entityId, it.lastError != null)
        } +
            shelved
                .filter {
                    it.ownerId == ownerId &&
                        !it.patchId.startsWith(
                            SyncDeadLetterEntity.INBOUND_PREFIX,
                        )
                }.map {
                    PendingSyncDocumentRow(it.profileId, it.entityType, it.entityId, true)
                }
    return rows.groupBy { Triple(it.profileId, it.entityType, it.entityId) }.values.map { changes ->
        changes.first().copy(rejected = changes.any { it.rejected })
    }
}
