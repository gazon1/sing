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
     * Runs an operation that destroys an account with exclusive ownership of the
     * sync cycle.
     *
     * The cycle is held still for the whole of [block]: the cycle that was already
     * running is waited for, a request that was queued before the operation is
     * served by the operation's own final cycle, and no cycle can start until
     * [block] has returned. [block] receives the outcome of that final cycle — the
     * delivery of the account that is about to be erased, run under the session
     * that owns it.
     *
     * It exists because the operation is not one call. A switch delivers the
     * departing account's work, erases its rows, and signs the new account in, and
     * a cycle that runs between the delivery and the erase undoes the erase: it
     * reads the incarnation the erase has just rotated, so the guard that rejects
     * work captured before the erase does not reject it, and the departing
     * account's documents come back. Only the owner of the cycle can promise that
     * no cycle runs in between, which is why this is here and not a flag on the
     * caller.
     *
     * @param block the operation, which receives the outcome of the final cycle.
     * @return whatever [block] returns.
     */
    suspend fun <T> withExclusiveCycle(block: suspend (delivery: SyncOutcome) -> T): T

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
