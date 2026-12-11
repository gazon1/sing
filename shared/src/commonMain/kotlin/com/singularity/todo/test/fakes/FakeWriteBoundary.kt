package com.singularity.todo.test.fakes

import com.singularity.todo.feature.tasks.domain.model.Task
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * The write boundary of [FakeTaskRepository] — the lock, the marker and the
 * rollback that stand in for the database's write transaction.
 *
 * It lives in its own file because the repository is already at the size limit
 * the `LargeClass` rule allows, and because the boundary is a thing of its own:
 * what a write is, who may make one and what a failed write leaves behind.
 *
 * @param store the rows the write reads and writes.
 * @param hook the hook that runs inside every write, while the lock is held.
 *
 * Simplification audit (issue #3387): the ownership check (job equality / direct-child
 * membership) and the snapshot/rollback mechanics are already separated in the `write`
 * body, and the fail-closed rule for unattributable ownership (NonCancellable, detached
 * root jobs) is required by the write-boundary tests. No safe simplification that keeps
 * those guarantees was found, so the implementation is left unchanged.
 */
internal class FakeWriteBoundary(private val store: InMemoryStore<Task>, private val hook: suspend () -> Unit) {
    /**
     * One writer at a time, the way the database has one write connection.
     *
     * Production serialises every write transaction, so a read-modify-write that
     * reads and writes inside one transaction cannot interleave with another
     * writer's write. The fake has no transaction, so this lock is what gives it
     * the same property: the read and the write of one operation are one
     * critical section, and a second writer reads what the first one wrote.
     */
    private val lock = Mutex()

    /**
     * Runs [block] as one write: the hook first, then the write itself.
     *
     * ## Why a nested write joins the outer one
     *
     * The database's nested write joins the outer transaction — a savepoint on the
     * same connection — so a write made *inside* a write is part of it, not a
     * second one. The fake has to say the same, or a write that nests deadlocks on
     * a lock it already holds: the series write that re-plans the occurrences calls
     * back into the repository while it holds the write.
     *
     * The nesting is therefore recognised by the context: a write that finds
     * itself inside one runs without taking the lock again, and without running
     * the hook — the hook belongs to the outermost write.
     *
     * The context alone does not say *who* nests: a child coroutine of the write
     * inherits the marker as well, and a write made there is a second writer
     * rather than a savepoint. The marker therefore carries the job of the
     * coroutine that owns the write, and a write that comes from another job is
     * refused rather than mistaken for a savepoint.
     *
     * ## Who may nest
     *
     * A write joins the write around it when it comes from the coroutine that
     * owns it, or from a coroutine that owner started itself. The job hierarchy
     * says exactly that: the owner is the job of the coroutine that runs the
     * write block, and a coroutine the owner starts is its child.
     *
     * Everything else is a second writer, and the fake refuses it: a coroutine
     * further down the hierarchy, and every coroutine that has lost its place
     * in it. A non-cancellable section (`withContext(NonCancellable)`) replaces
     * the job of the coroutine that enters it: **inside** the section the
     * current job is the root `NonCancellable` job, which has no parent that
     * points at the owner. Such a write cannot be attributed to the write it is
     * nested in, and a write that cannot be attributed is refused rather than
     * mistaken for a savepoint. When the section returns, the original job of
     * the coroutine is restored, and a write made then is a write of that
     * coroutine again.
     *
     * The public job API cannot tell the callback's own continuation from one
     * that a coroutine the callback started produced: inside the section both
     * are the root `NonCancellable` job, and the API does not link a root job
     * to the coroutine that created it. The fake therefore refuses both — it
     * fails closed rather than guess.
     *
     * Production joins an inherited write to the transaction — Room hands the
     * connection to the coroutine that inherited it — so the fake is stricter
     * here. A fake that is stricter than production is the safe direction to be
     * wrong in: it refuses a write a test does not need, where a fake that
     * accepted it would let a second writer through. Nothing in production
     * detaches from the write it is nested in — the callbacks the repository
     * runs inside the write do not start coroutines of their own — so no
     * production behaviour depends on the difference.
     *
     * ## Why the callback runs in a coroutine of its own
     *
     * The callback the repository runs inside the write is the one place where a
     * nested write is expected — production runs it in the same transaction. It
     * runs in a coroutine of its own, one level below the owner ([insideTheWrite]),
     * so that a coroutine the *callback* starts is one level further away and is
     * refused the way a coroutine further away from the owner is.
     *
     * ## Why a failed write leaves nothing behind
     *
     * A database transaction that fails rolls back: the rows it wrote are gone.
     * The fake restores the state it had before the outermost write, so a test
     * that provokes a failure sees what production would leave behind — a series
     * that still carries the rule it carried before, not one that carries half a
     * write.
     */
    suspend fun <T> write(block: suspend () -> T): T {
        val scope = coroutineContext[WriteScope]
        if (scope != null) {
            // A write inside a write is a savepoint — but only when it comes from
            // the coroutine that owns the write, or from a coroutine that owner
            // started itself.
            //
            // A write made in a coroutine of its own inherits the marker and is a
            // second writer that happens to run inside the first one's critical
            // section: it would take no lock of its own, and its failure would
            // roll back a write it never joined. Such a write is refused rather
            // than mistaken for a savepoint.
            //
            // The job hierarchy is what says whose write it is: the owner is the
            // job of the coroutine that runs the write block, and a coroutine the
            // owner starts is its child. Everything else — a coroutine further
            // down the hierarchy, and a coroutine whose current job is the root
            // `NonCancellable` job (a non-cancellable section replaces the job of
            // the coroutine that enters it *for the duration of the section*; the
            // original job returns when the section returns) — cannot be
            // attributed to the write it is nested in, and is refused. The public
            // job API does not link a root job to the coroutine that created it,
            // so the fake cannot tell the callback's own continuation from one a
            // coroutine it started produced; it fails closed on both rather than
            // guess.
            val current = coroutineContext[Job]
            val owner = scope.owner
            val owned =
                owner != null &&
                    (owner === current || owner.children.any { it === current })
            check(owned) {
                "A write may not run in a coroutine the write it is nested in did not start — " +
                    "the write is a critical section, and a second writer inside it corrupts " +
                    "a write it never joined"
            }
            // A nested write is a savepoint: when it fails, it rolls back to the
            // state it started from, and the write around it stays valid. The
            // database says the same — `ROLLBACK TRANSACTION TO SAVEPOINT` undoes
            // the nested write and leaves the outer transaction alone.
            val before = store.snapshot()
            var committed = false
            try {
                val written = block()
                committed = true
                return written
            } finally {
                if (!committed) store.update { before }
            }
        }
        return lock.withLock {
            withContext(WriteScope()) {
                // The owner is the job of the coroutine that holds the write, and it
                // is read *here*, inside the context: `withContext` gives the block a
                // job of its own, and the job that asked for the write is that job's
                // parent. A nested write made in the same call stack runs under the
                // job of this block, so it is the owner; a write made in a coroutine
                // the owner started runs under a job of its own, and that job is the
                // owner's child.
                coroutineContext[WriteScope]?.owner = coroutineContext[Job]
                val before = store.snapshot()
                var committed = false
                try {
                    // The hook runs in a coroutine of its own: a write that a test
                    // starts in a child of the hook is then a coroutine further away
                    // from the owner, and the boundary refuses it.
                    async { hook() }.await()
                    val written = block()
                    committed = true
                    written
                } finally {
                    // A failed write leaves nothing behind — a rollback that also
                    // covers the cancellation, like the database's transaction.
                    if (!committed) store.update { before }
                }
            }
        }
    }

    /**
     * The marker that says "this coroutine is inside a write".
     *
     * A context element rather than a flag on the repository: the flag would be
     * shared by every coroutine, so a second writer would take it for its own and
     * run without the lock while the first writer still holds it.
     *
     * The element carries the job of the coroutine that owns the write, because
     * a context element is inherited: a child coroutine of the write carries the
     * marker too, and without the owner the two cannot be told apart — a
     * savepoint and a second writer look the same to the marker.
     *
     * The owner is the job of the coroutine that runs the write **block**, and it
     * is set inside the block: the block runs under a job of its own — the one
     * `withContext` gives it — and the job that asked for the write is that job's
     * parent. A write made in the same call stack runs under the block's job — it
     * is the owner — and a write made in a coroutine the block started runs under
     * a job of its own: the owner's child, and a write that joins the write.
     *
     * The callback the repository runs inside the write runs in a coroutine of
     * its own, one level below the owner ([insideTheWrite]), so that a coroutine
     * the callback starts is one level further away and is refused.
     */
    private class WriteScope(var owner: Job? = null) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WriteScope>
    }
}

/**
 * Runs [block] as part of the write it was called from.
 *
 * The repository runs the caller's callback inside its write, and production
 * runs it in the same transaction: a write the callback makes is a savepoint of
 * that transaction. The fake marks the callback the same way, so a write made
 * there joins the write instead of waiting for a lock the write itself holds.
 *
 * The marker gives the callback a coroutine of its own — one level below the
 * owner of the write. The write recognises a savepoint by the job hierarchy:
 * the owner itself, or a coroutine the owner started. A coroutine the *callback*
 * starts is then one level further away, and it is refused the way a coroutine
 * further away from the owner is.
 *
 * A write made **inside** a non-cancellable section of the callback is refused
 * as well: for the duration of the section the callback's job is replaced by the
 * root `NonCancellable` job, and the fake cannot tell the callback's own
 * continuation from one a detached descendant produced. Production joins such a
 * write to the transaction as a savepoint — Room hands the connection to the
 * coroutine that inherited it — so the fake is stricter there than production
 * is. When the section returns, the callback's own job is restored, and a write
 * made then is a write of the callback again.
 */
internal suspend fun <T> insideTheWrite(block: suspend () -> T): T = withContext(WriteCallback()) { block() }

/**
 * The marker that says "this coroutine is inside the callback of a write".
 *
 * A separate marker from the one the write itself carries: the write's marker
 * says "this coroutine is inside a write" and is inherited by every coroutine
 * that runs in it, while this one is only ever set around the callback the
 * repository runs.
 *
 * It carries nothing: the write does not weigh the marker, it weighs the *job*
 * of the coroutine that makes the write against the job of the owner. The marker
 * only gives the callback its own level in the hierarchy, so that a coroutine
 * the callback starts is a level further away from the owner and cannot be
 * mistaken for the owner's own.
 */
private class WriteCallback : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WriteCallback>
}
