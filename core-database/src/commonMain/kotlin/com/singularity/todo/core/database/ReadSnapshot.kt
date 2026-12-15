package com.singularity.todo.core.database

import androidx.room3.withReadTransaction

/**
 * A read that sees one state of the database.
 *
 * ## What this guarantees — and what it does not
 *
 * The queries inside one [read] block see one state of the database: a row
 * written between two of them is in neither of them or in both. That is the
 * whole promise, and it is a promise about *the reads inside the block*.
 *
 * It is not a promise about anything outside the block: the files an export
 * copies and the archive it writes happen after the transaction has closed,
 * so no transaction spans the copying of the account's files. Where the
 * exporter draws that line is a decision about the archive's contract, not a
 * detail a port can settle on its own; see
 * `docs/decisions/2026-12-14-the-export-reads-the-account-in-one-snapshot.md`.
 *
 * ## Why this exists
 *
 * What this port is for is the case where several tables hold one thing and
 * have to be read together. The chat transcript is that case: a message hangs
 * off a conversation by a foreign key, and that key checks the id and not the
 * owner. Read apart, the archive can miss a message that was written while
 * the export ran — a word of the account that the archive does not carry, and
 * nobody is told — and it can carry a message whose conversation it has not
 * read yet, which is an archive that cannot be restored.
 *
 * ## Why a port and not the database itself
 *
 * The same reason [UnitOfWork] is a port: the caller asks for a read, not for
 * a transaction, and a test can hand it a read that is the read. The Room
 * implementation is one class; the fake is another.
 */
interface ReadSnapshot {
    /**
     * Runs [block] inside one read transaction.
     *
     * @return whatever [block] returns, so a call site that needs what it read
     *   still has it.
     */
    suspend fun <R> read(block: suspend () -> R): R
}

/**
 * [ReadSnapshot] over the Room database.
 *
 * Room's [withReadTransaction] is the seam, and it works the way
 * [RoomUnitOfWork] does: a suspend DAO call made inside the block reuses the
 * transaction's connection, so the two reads of the block see the same state
 * of the database.
 */
class RoomReadSnapshot(private val database: AppDatabase) : ReadSnapshot {
    override suspend fun <R> read(block: suspend () -> R): R = database.withReadTransaction { block() }
}
