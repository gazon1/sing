package com.singularity.todo.core.sync.engine

import androidx.room3.withWriteTransaction
import com.singularity.todo.core.database.AppDatabase
import com.singularity.todo.core.sync.SyncStateEntity
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncScope

/**
 * The Room adapter of the cursor port.
 *
 * ## The cursor and the lease are one thing here
 *
 * The contract's cursor port does two jobs: it hands the pull the position it should
 * resume from, and it carries the lease of the scope incarnation that position belongs
 * to. The lease is the guard of the commit: a cursor may only move while the lease it
 * was captured with is still live, because the cursor says "this account has read up to
 * here", and a cursor written for a scope that was deleted or recreated is a statement
 * about a history that is gone.
 *
 * ## Where the cursor lives
 *
 * The app already keeps a per-scope download position — the row of "sync_state" that
 * says how far the scope has been pulled. The contract's cursor is opaque text, and
 * the app's position is a log sequence number, so the number is written as its decimal
 * text and read back the same way. The row is the app's, the semantics are the same,
 * and no new table and no new column is needed for the engine's cursor.
 *
 * @param database the app's database.
 * @param leases the issuer that mints and verifies the lease of a scope.
 */
class RoomSyncCursorStore(private val database: AppDatabase, private val leases: SyncScopeLeaseIssuer) :
    SyncCursorStore {
    private val stateDao get() = database.syncStateDao()

    /**
     * The current cursor of [scope] together with the lease of its live incarnation.
     *
     * Null when the scope is gone: a scope whose profile was deleted has no lease, and
     * a cycle that captured nothing must not write anything.
     *
     * A scope that is live but has no cursor yet is not null: the checkpoint carries the
     * lease and no cursor, and the pull starts at the beginning without a lease to
     * compare against — which would make every write of the cycle look stale.
     */
    override suspend fun capture(scope: SyncScope): CursorCheckpoint? {
        val lease = leases.mint(scope) ?: return null
        val row = stateDao.get(scope.ownerId, scope.profileId)
        val cursor = row?.lastLsn?.takeIf { it > 0 }?.let { SyncCursor(it.toString()) }
        return CursorCheckpoint(scope = scope, cursor = cursor, lease = lease)
    }

    /**
     * Moves the cursor of [checkpoint] to [nextCursor], while the captured lease is live.
     *
     * The check and the write are one transaction: the commit is the point where the
     * engine promises that the applied events are durable, so it may not happen after
     * the scope was deleted, recreated or switched. A stale lease leaves the cursor
     * exactly where it was.
     */
    override suspend fun commit(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
    ) {
        val lsn = nextCursor.value.toLongOrNull() ?: return
        database.withWriteTransaction {
            // The checkpoint carries the lease of the scope it belongs to, and only that
            // scope may be moved by it: a lease of another profile of the same owner says
            // nothing about this one, so the cursor of a foreign profile is not moved by
            // it — and no row is created for a scope the lease never spoke for.
            if (leases.requireLive(checkpoint.scope, checkpoint.lease) == null) return@withWriteTransaction
            // The row is created when the scope has none: a scope that has never been
            // pulled still has to be able to say how far it has been pulled.
            stateDao.insertIfAbsent(
                SyncStateEntity(ownerId = checkpoint.scope.ownerId, profileId = checkpoint.scope.profileId),
            )
            stateDao.setLastLsn(checkpoint.scope.ownerId, checkpoint.scope.profileId, lsn)
        }
    }
}
