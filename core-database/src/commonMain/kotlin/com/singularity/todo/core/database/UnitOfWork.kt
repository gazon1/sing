package com.singularity.todo.core.database

import androidx.room3.withWriteTransaction
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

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
     * A failure does not stop the run: the work that waits for the commit is a set of
     * obligations, and one of them failing must not leave the others undone — the
     * drafts still have to go when the attachment files could not. Every action runs,
     * and the failures are collected: the first one is the cause, the others hang
     * under it as suppressed, so nothing is lost and nothing is swallowed.
     *
     * The failure reaches the caller as an [AfterCommitFailure] — a failure that says
     * "the transaction committed, and the work after it is still owed", which is not
     * the same thing as a rollback, and must not be read as one.
     *
     * ## Why the set is not cancellable
     *
     * The transaction has committed: there is no way back to it, and a caller that
     * stops listening cannot un-commit it. So the obligations that wait for the
     * commit run outside the cancellation of the caller — otherwise the caller that
     * was cancelled halfway through would leave the rest of the set unstarted, and
     * the drafts of a deleted profile would stay in the store with nobody left to
     * clear them. The attachment files have a journal of their own and can be
     * retried; the drafts have none.
     *
     * The cancellation is not lost by that: it is remembered, and it is raised again
     * once the set is done, so the caller still hears that it was stopped. It stays
     * a cancellation — it does not become an [AfterCommitFailure], and it is not
     * masked by an ordinary failure of the work.
     *
     * The cancellation of an obligation is remembered, not obeyed: the rest of the
     * set still owes its work. It is raised again once the set is done, so nothing
     * is swallowed — the rule that bans a swallowed cancellation is satisfied by
     * that rethrow, not by the line that remembers it.
     */
    @Suppress("TooGenericExceptionCaught", "NoSwallowedCancellation")
    suspend fun run() {
        var firstFailure: Throwable? = null
        var cancellation: CancellationException? = null
        // The job of the caller, remembered before the work starts: the caller may
        // stop listening while the work runs, and the work still has to end with
        // that fact reaching the caller.
        val caller = currentCoroutineContext().job
        // The set runs outside the cancellation of the caller, and the exception it
        // ends with leaves this function outside it too: a failure that travels
        // through a coroutine boundary comes back as a copy of itself, and the copy
        // would hide the cause that the caller has to see.
        val outcome =
            withContext(NonCancellable) {
                for (action in work) {
                    try {
                        action()
                    } catch (cancelled: CancellationException) {
                        // A cancellation inside the work is remembered, not obeyed:
                        // the other obligations still owe their work, and a caller
                        // that stopped listening must not be the reason they are
                        // skipped.
                        if (cancellation == null) {
                            cancellation = cancelled
                        }
                    } catch (failure: Throwable) {
                        if (firstFailure == null) {
                            firstFailure = failure
                        } else if (failure !== firstFailure && failure !== cancellation) {
                            // The first failure keeps the others: the cause says what
                            // went wrong, and the suppressed ones say what else did.
                            firstFailure.addSuppressed(failure)
                        }
                    }
                }

                // The set is done; now it is decided what leaves this function.
                outcomeOf(firstFailure, cancellation, stoppedCaller(caller))
            }
        if (outcome != null) {
            throw outcome
        }
    }

    /**
     * The exception that leaves the work, if any.
     *
     * A cancellation wins over an ordinary failure: it is the caller's own fact,
     * and an ordinary failure of the work does not get to hide it. An ordinary
     * failure of the work hangs under the cancellation as suppressed, so nothing is
     * lost either way. With no cancellation at all, the ordinary failure becomes
     * an [AfterCommitFailure] — the failure that says the transaction committed and
     * the work is still owed.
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

/**
 * The transaction committed, and the work that waits for the commit failed.
 *
 * ## Why this is not a rollback
 *
 * The two failures look alike from the outside — an exception comes out of the same
 * call — and they mean opposite things:
 *
 * - a **rollback** means the database is as it was: the rows are back, and the caller
 *   may try the whole operation again;
 * - an **after-commit failure** means the database is as the operation wanted it: the
 *   rows are gone, and what is left is work that lives outside the transaction — a
 *   file, a draft — and is still owed.
 *
 * A caller that reads the second as the first retries a destructive operation that
 * already happened, or leaves the app working with an identity the database has
 * already forgotten. So the failure says which of the two it is.
 *
 * @property cause the first failure of the post-commit work; the others are suppressed
 *   under it.
 */
class AfterCommitFailure(message: String, cause: Throwable) : IllegalStateException(message, cause)
