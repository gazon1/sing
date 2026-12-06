package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.ReadSnapshot

/**
 * [ReadSnapshot] that runs the block and nothing else.
 *
 * The mirror of [FakeUnitOfWork], and for the same reason: the fake database
 * has no transactions to speak of, so a test that only wants the reads to run
 * gets the shape of the read. The guarantee itself — that the reads of the
 * block see one state of the database — is asserted against a real database,
 * in the test that has one.
 *
 * The hooks are how a test watches the read: they say what is true while the
 * read happens, and what is true once it is over.
 */
class FakeReadSnapshot(private val before: suspend () -> Unit = {}, private val after: suspend () -> Unit = {}) :
    ReadSnapshot {
    /** How many reads have been opened, so a test can assert one was. */
    var opens: Int = 0
        private set

    override suspend fun <R> read(block: suspend () -> R): R {
        opens++
        before()
        try {
            return block()
        } finally {
            after()
        }
    }
}
