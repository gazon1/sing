package com.singularity.todo.core.database

import androidx.room3.withWriteTransaction

/**
 * A write that either lands whole or not at all.
 *
 * ## Why this exists
 *
 * Every repository that writes a synced entity does the same two things: it writes the
 * row, and then it enqueues a patch describing the change. Those are two stores — the
 * entity table and `sync_outbox` — reached through two different abstractions, inside
 * one database.
 *
 * Without a transaction the pair can be split by any failure between them, and the two
 * halves fail in opposite directions:
 *
 * - **Row written, patch not enqueued.** The user's edit exists locally and will never
 *   reach the server. There is no counter, no queue row, and nothing on the pull path
 *   to notice — the device is quietly a local-only edit the user believes is syncing.
 * - **Patch enqueued, row not written.** The server is told about a document the device
 *   does not have. The receiving devices apply a change nobody made here, and the
 *   originating row's next edit is diffed against a shadow describing a state the
 *   device never had.
 *
 * See ADR `2026-10-05-who-owns-a-row-and-the-patch-that-describes-it`.
 *
 * ## Why a port and not the database itself
 *
 * Six repositories need this, and handing each of them the `AppDatabase` would put the
 * transaction shape in six places — each of which will next be edited for an unrelated
 * reason by a different person, and each of which is correct only while nobody adds a
 * write to the middle. One unit of work is correct once and is checked once. See
 * option 2 in that ADR, and option 1 for what was rejected.
 */
interface UnitOfWork {
    /**
     * Runs [block] inside one write transaction.
     *
     * Nested calls join the outer transaction rather than opening their own, so a
     * repository that already writes through another one does not deadlock or commit
     * twice.
     *
     * @return whatever [block] returns, so a call site that needs the written row still
     *   has it.
     */
    suspend fun <R> write(block: suspend () -> R): R

    /**
     * Runs [block] inside one write transaction, and hands it a **registrar**: a way
     * to register work that may only happen once the transaction has committed.
     *
     * Some of the work a transaction sets up is not a row — a file cannot be
     * un-deleted by a rollback — and doing it inside the transaction leaves the two
     * halves of the operation out of step: the rows come back on a rollback and the
     * files do not. The registrar is the way out of that. The owner of the transaction
     * passes it down to whoever has the work, and the work runs when the transaction
     * that owns it commits.
     *
     * A nested call gets a registrar of its own, and that registrar's work runs
     * when the *nested* block returns — which is before the outer transaction
     * commits. So the registrar that means "after the commit" is the one the
     * **outermost** owner holds, and the owner has to hand it down: a nested caller
     * that wants post-commit work has to be given the outer registrar, because it
     * cannot find it by asking.
     *
     * @return whatever [block] returns, so a call site that needs the written row still
     *   has it.
     */
    suspend fun <R> writeWithAfterCommit(block: suspend (registerAfterCommit: (suspend () -> Unit) -> Unit) -> R): R
}

/**
 * [UnitOfWork] over the Room database.
 *
 * Room's [withWriteTransaction] is the seam, and it works because a suspend DAO call
 * made inside the block reuses the transaction's connection rather than taking its own
 * — which is what lets the entity write and the outbox write, both of them DAO calls
 * reached through different repositories, share one commit. `UnitOfWorkIsAtomicTest`
 * asserts that against a real database rather than trusting it.
 */
class RoomUnitOfWork(private val database: AppDatabase) : UnitOfWork {
    override suspend fun <R> write(block: suspend () -> R): R = database.withWriteTransaction { block() }

    override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R {
        val afterCommit = PostCommitWork()
        // The transaction commits inside `withWriteTransaction`: the work that
        // waits for the commit runs after it returns, and never after a rollback —
        // a failed transaction throws, and the work stays unregistered.
        val result = database.withWriteTransaction { block(afterCommit::register) }
        afterCommit.run()
        return result
    }
}

/**
 * The work that waits for the commit of the transaction it was registered in.
 *
 * A file is not a row: the database can give a row back on a rollback, and it
 * cannot give a file back. So the deletion of a file has to wait for the commit
 * that made it necessary — and a failure of the file operation has to leave the
 * work registered, so that a later run can try again.
 */
private class PostCommitWork {
    private val work = mutableListOf<suspend () -> Unit>()

    fun register(action: suspend () -> Unit) {
        work += action
    }

    /**
     * Runs the registered work, in order.
     *
     * A failure stops the run and reaches the caller of the transaction: the work
     * that failed is still owed, and the journal says what — so the failure is not
     * swallowed and not turned into a successful transaction.
     */
    suspend fun run() {
        for (action in work) {
            action()
        }
    }
}
