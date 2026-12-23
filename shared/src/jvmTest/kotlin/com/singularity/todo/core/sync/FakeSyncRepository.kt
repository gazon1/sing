@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.sync

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope

/**
 * Fake implementation of [SyncRepository] for tests.
 */
open class FakeSyncRepository(private val testScope: TestScope? = null) : SyncRepository {
    private val _status = MutableStateFlow<SyncEngineStatus>(SyncEngineStatus.Idle)
    override val status: StateFlow<SyncEngineStatus> = _status.asStateFlow()

    private val _lastPush = MutableStateFlow<Result<PushSummary>?>(null)
    override val lastPush: StateFlow<Result<PushSummary>?> = _lastPush.asStateFlow()

    private val _lastPull = MutableStateFlow<Result<PullSummary>?>(null)
    override val lastPull: StateFlow<Result<PullSummary>?> = _lastPull.asStateFlow()

    val enqueuedEntities = mutableListOf<SyncableEntity>()
    val enqueuedScopes = mutableListOf<SyncScope>()

    /** Set to make every enqueue fail with this error. */
    var enqueueFailure: Throwable? = null

    var syncOnceCalled = false
    var syncOnceCallCount = 0

    /**
     * If true, [syncOnce] yields for 10 ms to simulate an async network call.
     * Also sets status to Pushing while running, so a concurrent call returns Skipped.
     */
    var syncOnceYields = false

    var syncOnceResult: Result<SyncOutcome> =
        Result.success(
            SyncOutcome.Completed(Result.success(PushSummary(0, 0, 0)), Result.success(PullSummary(0, 0, 0))),
        )
    val syncOnceOutcome get() = syncOnceResult.getOrThrow()

    /** Tracks the most recent syncOnce Job when [testScope] is provided. */
    var lastSyncOnceJob: Job? = null
        private set

    fun setStatus(status: SyncEngineStatus) {
        _status.value = status
    }

    override suspend fun enqueue(entity: SyncableEntity): Result<Unit> {
        enqueueFailure?.let { return Result.failure(it) }
        enqueuedEntities.add(entity)
        return Result.success(Unit)
    }

    override suspend fun enqueue(entities: List<SyncableEntity>): Result<Unit> {
        enqueueFailure?.let { return Result.failure(it) }
        enqueuedEntities.addAll(entities)
        return Result.success(Unit)
    }

    override suspend fun enqueue(
        entities: List<SyncableEntity>,
        scope: SyncScope,
    ): Result<Unit> {
        enqueueFailure?.let { return Result.failure(it) }
        enqueuedScopes.add(scope)
        enqueuedEntities.addAll(entities)
        return Result.success(Unit)
    }

    override suspend fun syncOnce(): SyncOutcome {
        // No coalescing guard here, and there must not be one: the real repository
        // delegates to SyncCoordinator, which owns the cycle. A fake that re-implemented
        // the guard used to be a test of the fake — it passed while the production guard
        // had a hole in it, because the two are different code.
        syncOnceCalled = true
        syncOnceCallCount++
        if (syncOnceYields) {
            _status.value = SyncEngineStatus.Pushing
            delay(1)
            _status.value = SyncEngineStatus.Idle
        }
        return syncOnceResult.getOrThrow()
    }

    /**
     * The barrier, answered with the scripted outcome.
     *
     * The fake has no cycle to hold still, so the delivery it reports is the one
     * [syncOnce] would have produced: the same scripted outcome, and the same
     * record that the delivery was asked for.
     */
    override suspend fun <T> withExclusiveCycle(block: suspend (delivery: SyncOutcome) -> T): T = block(syncOnce())

    override fun startScheduledSync(interval: kotlin.time.Duration) { /* no-op */ }

    override fun stopScheduledSync() { /* no-op */ }

    override fun close() { /* no-op */ }

    override suspend fun testConnection(): ConnectionTestResult = ConnectionTestResult.Success
}
