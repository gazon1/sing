package com.singularity.todo.core.sync

/** The document identity shown in the current profile's lists. */
data class PendingSyncDocumentKey(val entityType: String, val entityId: String)

/** Pending documents in the current profile, and the state of the owner's outgoing work. */
data class PendingSyncSnapshot(
    val documents: Set<PendingSyncDocumentKey> = emptySet(),
    val hasPending: Boolean = false,
    val hasRejected: Boolean = false,
)

internal fun List<PendingSyncDocumentRow>.forScope(scope: SyncScope): PendingSyncSnapshot =
    PendingSyncSnapshot(
        documents =
            filter { row ->
                (!scope.isAccountScoped && row.profileId == scope.profileId) ||
                    (row.profileId.isEmpty() && row.entityType == DocType.Profile.key)
            }.mapTo(mutableSetOf()) { PendingSyncDocumentKey(it.entityType, it.entityId) },
        hasPending = isNotEmpty(),
        hasRejected = any { it.rejected },
    )

internal fun SyncEngineStatus.withPending(pending: PendingSyncSnapshot): SyncEngineStatus =
    when {
        this != SyncEngineStatus.Idle -> this
        pending.hasRejected -> SyncEngineStatus.ChangeRejected
        pending.hasPending -> SyncEngineStatus.Pending
        else -> this
    }
