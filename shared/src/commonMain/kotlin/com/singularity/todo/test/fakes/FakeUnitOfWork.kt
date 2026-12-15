package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.AfterCommitFailure
import com.singularity.todo.core.database.UnitOfWork
import kotlin.coroutines.cancellation.CancellationException

/**
 * [UnitOfWork] that runs the block and nothing else.
 *
 * ## Why a repository test uses this rather than the Room one
 *
 * `UnitOfWorkIsAtomicTest` is what asserts that a unit of work actually rolls back,
 * against a real database. That test cannot be merged into every repository test
 * without putting a database file and a `slow` tag in front of assertions about tag
 * colours and read isolation.
 *
 * So repository tests get the *shape* — a block that runs — and one file carries the
 * *guarantee*. Splitting them this way keeps the guarantee tested once, in the only
 * place that can actually observe it, instead of diluted across a dozen tests that
 * would each only prove the block was called.
 *
 * ## What these tests therefore do not prove
 *
 * That these particular repositories opened a transaction. They prove the write and
 * the enqueue both happened, in order, and nothing else changed. A repository that
 * dropped its `unitOfWork.write { … }` wrapper would keep every one of these tests
 * green — which is a real limit of this double and the reason the port's own test is
 * a separate class rather than a fixture these tests reuse.
 */
class FakeUnitOfWork : UnitOfWork {
    /** How many transactions have been opened, so a test can assert one was. */
    var opens: Int = 0
        private set

    override suspend fun <R> write(block: suspend () -> R): R {
        opens++
        return block()
    }

    override suspend fun <R> writeWithAfterCommit(block: suspend ((suspend () -> Unit) -> Unit) -> R): R {
        opens++
        // The fake opens no transaction, so there is no commit to wait for: the
        // registered work runs right away, once the block has returned.
        //
        // The registrar the fake hands out collects the work instead of running
        // it, because the work it is given is a suspend lambda: a registrar that
        // cannot call it would be a registrar that does nothing.
        //
        // The fake cannot show what the real one shows — work that runs after the
        // commit of a transaction that a rollback can undo. `UnitOfWorkIsAtomicTest`
        // is the carrier that carries the guarantee; this one carries the shape.
        val pending = mutableListOf<suspend () -> Unit>()
        val registrar: (suspend () -> Unit) -> Unit = { action -> pending += action }
        val result = block(registrar)
        // The failure contract is the one of the real unit of work: a failure of the
        // work that waits for the commit reaches the caller as an
        // [AfterCommitFailure], because that is what tells a caller that the
        // transaction committed and the cleanup is still owed. A double that threw
        // the raw failure would let production code that reads the contract pass its
        // tests and fail in the application.
        var firstFailure: Throwable? = null
        pending.forEach { action ->
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (firstFailure == null) {
                    firstFailure = failure
                } else if (failure !== firstFailure) {
                    firstFailure.addSuppressed(failure)
                }
            }
        }
        firstFailure?.let { failure ->
            throw AfterCommitFailure(
                message = "The transaction committed, but the work that waits for the commit failed",
                cause = failure,
            )
        }
        return result
    }
}
