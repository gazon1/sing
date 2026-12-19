package com.singularity.todo.core.sync

import com.singularity.todo.core.error.AppError
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * Result of a connectivity test.
 */
sealed interface ConnectionTestResult {
    data object Success : ConnectionTestResult

    data class Failure(val error: AppError) : ConnectionTestResult
}

/**
 * Public facade for sync operations.
 *
 * Feature modules inject this — they must never depend on [SyncEngine] or [SyncRunner] directly.
 * Those classes are [internal] (Gradle module visibility).
 */
interface SyncRepository : AutoCloseable {
    /** Current sync engine status. */
    val status: StateFlow<SyncEngineStatus>

    /** Pending work is derived from the durable queue and the outbound shelf. */
    val pendingSync: Flow<PendingSyncSnapshot> get() = flowOf(PendingSyncSnapshot())

    /** Last push result, or null before first push. */
    val lastPush: StateFlow<Result<PushSummary>?>

    /** Last pull result, or null before first pull. */
    val lastPull: StateFlow<Result<PullSummary>?>

    /**
     * Tests connectivity to the sync server.
     */
    suspend fun testConnection(): ConnectionTestResult

    /**
     * Enqueues [entity] for sync (writes to local outbox).
     * Returns [Result.success] if the entity was written to the outbox.
     */
    suspend fun enqueue(entity: SyncableEntity): Result<Unit>

    /**
     * Enqueues [entity] for sync under an explicit [scope], without reading the
     * active profile.
     *
     * The scope is named because the entity may not belong to the profile the
     * device is working in: a profile document belongs to the **account**, so it
     * is queued in the account scope (the scope whose profile id is empty).
     */
    suspend fun enqueue(
        entity: SyncableEntity,
        scope: SyncScope,
    ): Result<Unit> = enqueue(listOf(entity), scope)

    /**
     * Enqueues many entities for sync in one batch.
     *
     * The same contract as [enqueue], carried out in one pass: one patch per entity,
     * each replacing that entity's previously queued patch, each carrying the
     * entity's own state. Nothing is summarised and nothing is dropped.
     *
     * It exists because the per-entity path writes the sync clock to disk once per
     * entity, and a profile wipe of ten thousand rows paid that ten thousand times.
     *
     * Returns [Result.success] if the entities were written to the outbox.
     */
    suspend fun enqueue(entities: List<SyncableEntity>): Result<Unit>

    /**
     * Enqueues [entities] under an explicit [scope], without reading the active
     * profile. A profile reset uses this after capturing its identity once.
     */
    suspend fun enqueue(
        entities: List<SyncableEntity>,
        scope: SyncScope,
    ): Result<Unit> = enqueue(entities)

    /**
     * Runs one push + pull cycle.
     */
    suspend fun syncOnce(): SyncOutcome

    /**
     * Starts periodic sync at the given [interval].
     * Calls [SyncRunner.startScheduledSync].
     */
    fun startScheduledSync(interval: kotlin.time.Duration)

    /**
     * Stops periodic sync.
     * Calls [SyncRunner.stopScheduledSync].
     */
    fun stopScheduledSync()
}
