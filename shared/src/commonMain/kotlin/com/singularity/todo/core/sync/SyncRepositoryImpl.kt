package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.auth.AuthRepository
import com.singularity.todo.core.auth.Session
import com.singularity.todo.core.error.AppError
import com.singularity.todo.core.error.toMessage
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * Production implementation of [SyncRepository].
 *
 * Wires together [SyncEngine], [SyncRunner] and [SyncCoordinator].
 * The [SyncRunner] is started/stopped via [startScheduledSync]/[stopScheduledSync].
 *
 * This class is [internal] because it exposes [SyncEngine] and [SyncRunner] (both internal).
 */
internal class SyncRepositoryImpl(
    private val engine: SyncEngine,
    private val runner: SyncRunner,
    private val coordinator: SyncCoordinator,
    private val api: SyncApiClient,
    private val authRepository: AuthRepository,
    private val log: Logger = Logger.withTag("SyncRepository"),
) : SyncRepository {
    override val status: StateFlow<SyncEngineStatus> = runner.status
    override val pendingSync = engine.pendingSync
    override val lastPush: StateFlow<Result<PushSummary>?> = runner.lastPush
    override val lastPull: StateFlow<Result<PullSummary>?> = runner.lastPull

    override suspend fun testConnection(): ConnectionTestResult {
        authRepository.currentSession.value as? Session.SignedIn
            ?: return ConnectionTestResult.Failure(
                AppError.Validation("Not signed in", code = "sync.connection.not_signed_in"),
            )
        // No user id: the transport authenticates as whoever the session is, and a
        // client-supplied id here would be an argument the client could set wrongly.
        return api.testConnection().fold(
            onSuccess = { ConnectionTestResult.Success },
            onFailure = {
                ConnectionTestResult.Failure(
                    it as? AppError ?: AppError.Unknown(it.toMessage(), code = "sync.connection.failed"),
                )
            },
        )
    }

    override suspend fun enqueue(entity: SyncableEntity): Result<Unit> = engine.enqueue(entity)

    override suspend fun enqueue(
        entity: SyncableEntity,
        scope: SyncScope,
    ): Result<Unit> = engine.enqueue(entity, scope)

    override suspend fun enqueue(entities: List<SyncableEntity>): Result<Unit> = engine.enqueueAll(entities)

    override suspend fun enqueue(
        entities: List<SyncableEntity>,
        scope: SyncScope,
    ): Result<Unit> = engine.enqueueAll(entities, scope)

    /**
     * Requests a cycle and waits for its outcome.
     *
     * Coalescing and mutual exclusion both live in [SyncCoordinator]. This method
     * holds no state of its own, which is the point: a guard built here would be
     * readable by anyone, and the previous one was — see [SyncCoordinator] for why
     * reading the engine's status could not work.
     */
    override suspend fun syncOnce(): SyncOutcome = coordinator.request()

    /**
     * The cycle is the coordinator's, so the barrier is the coordinator's too.
     *
     * The facade adds nothing here: a gate around the facade would be a gate the
     * coordinator's own entry points do not take, and the race this closes is
     * between the coordinator's cycle and the account's erasure.
     */
    override suspend fun <T> withExclusiveCycle(block: suspend (delivery: SyncOutcome) -> T): T =
        coordinator.withExclusiveCycle(block)

    override fun startScheduledSync(interval: Duration) {
        runner.startScheduledSync(interval)
    }

    override fun stopScheduledSync() {
        runner.stopScheduledSync()
    }

    override fun close() {
        runner.stopScheduledSync()
        // The coordinator is the facade's own single owner of the cycle, and it has a
        // lifecycle of its own: a trigger channel, a consumer coroutine, and a close
        // sentinel that releases the requests waiting for a cycle that will not come.
        // Stopping the periodic driver alone leaves that channel open, so a request
        // that arrives after the close still runs a cycle through a closed facade, and
        // the requests already waiting are never released.
        coordinator.close()
    }
}
