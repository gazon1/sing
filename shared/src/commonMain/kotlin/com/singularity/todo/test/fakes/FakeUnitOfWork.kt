package com.singularity.todo.test.fakes

import com.singularity.todo.core.database.AfterCommitFailure
import com.singularity.todo.core.database.UnitOfWork
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * [UnitOfWork] that runs the block and nothing else.
 *
 * ## It is a pass-through, not a transaction
 *
 * The block runs and the call returns. Nothing is undone when the block throws,
 * and two writers that share this unit of work share no isolation: there is no
 * transaction, no rollback, and no WAL behind it.
 *
 * So a carrier that claims a transactional guarantee — a rollback, an atomic
 * write, two rows that land together or not at all — must not bind this. It must
 * bind [com.singularity.todo.core.database.RoomUnitOfWork] against a real
 * database. The rule that says so is
 * `TransactionalCarrierBindsARealUnitOfWorkTest`: it reads the test names of
 * every carrier, and a name that claims a transaction next to a construction of
 * this class is a finding.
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
        runPendingWork(pending)
        return result
    }

    /**
     * Runs the work that waits for the commit, with the contract of the real unit
     * of work.
     *
     * The failure contract is the one of the real unit of work: a failure of the
     * work that waits for the commit reaches the caller as an
     * [AfterCommitFailure], because that is what tells a caller that the
     * transaction committed and the cleanup is still owed. A double that threw
     * the raw failure would let production code that reads the contract pass its
     * tests and fail in the application.
     *
     * The set of obligations is not cancellable, and the fake says so too: a
     * cancellation of the caller must not leave the rest of the set unstarted,
     * and the cancellation still has to reach the caller afterwards. This is the
     * contract of the real unit of work, and a double that kept a different one
     * would let production code that reads the contract pass its tests and fail in
     * the application.
     *
     * The cancellation of an obligation is remembered, not obeyed: the rest of the
     * set still owes its work. It is raised again once the set is done, so nothing
     * is swallowed — the rule that bans a swallowed cancellation is satisfied by
     * that rethrow, not by the line that remembers it.
     */
    @Suppress("NoSwallowedCancellation")
    private suspend fun runPendingWork(pending: List<suspend () -> Unit>) {
        var firstFailure: Throwable? = null
        var cancellation: CancellationException? = null
        val caller = currentCoroutineContext().job
        // The set runs outside the cancellation of the caller, and the exception it
        // ends with leaves this function outside it too: a failure that travels
        // through a coroutine boundary comes back as a copy of itself, and the copy
        // would hide the cause that the caller has to see.
        val outcome =
            withContext(NonCancellable) {
                for (action in pending) {
                    try {
                        action()
                    } catch (cancelled: CancellationException) {
                        if (cancellation == null) {
                            cancellation = cancelled
                        }
                    } catch (failure: Throwable) {
                        if (firstFailure == null) {
                            firstFailure = failure
                        } else if (failure !== firstFailure && failure !== cancellation) {
                            firstFailure.addSuppressed(failure)
                        }
                    }
                }
                outcomeOf(firstFailure, cancellation, stoppedCaller(caller))
            }
        if (outcome != null) {
            throw outcome
        }
    }

    /**
     * The exception that leaves the work, if any — the contract of the real unit
     * of work, in one place.
     */
    private fun outcomeOf(
        firstFailure: Throwable?,
        cancellation: CancellationException?,
        stopped: CancellationException?,
    ): Throwable? {
        val headline = cancellation ?: stopped
        if (headline != null) {
            firstFailure?.let { failure ->
                if (failure !== headline) {
                    headline.addSuppressed(failure)
                }
            }
            return headline
        }
        return firstFailure?.let { failure ->
            AfterCommitFailure(
                message = "The transaction committed, but the work that waits for the commit failed",
                cause = failure,
            )
        }
    }

    /**
     * The cancellation of the caller, if the caller stopped listening.
     *
     * Not a suspend function on purpose: it turns the cancellation into a value
     * that the caller of this function raises, and a suspend function would have
     * to catch the cancellation to do that.
     */
    private fun stoppedCaller(caller: Job): CancellationException? =
        try {
            caller.ensureActive()
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
}
