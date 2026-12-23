package com.singularity.todo.core.sync

import co.touchlab.kermit.Logger
import com.singularity.todo.core.coroutines.AutoCloseableCoroutineScope
import com.singularity.todo.core.error.toAppError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single owner of the sync cycle.
 *
 * Every trigger — the periodic driver, the pull-to-refresh gesture, the
 * WorkManager job, the alarm broadcast — funnels through [request]. A conflated
 * channel collapses any number of them into one pending cycle, and exactly one
 * consumer reads it, so two cycles can never overlap.
 *
 * ## Why not a status check
 *
 * The previous implementation guarded re-entry with `engine.status.value.isRunning()`.
 * That is not a re-entry guard, it is a status read, and the engine resets the status
 * between its push phase and its pull phase: `push()` sets it to `Idle` on the way out
 * and `pull()` sets it to `Pulling` on the way in. A caller arriving in that window saw
 * `Idle` and started a second cycle. Two cycles meant two pulls racing on the same
 * download cursor and two pushes of the same outbox rows.
 *
 * The window is the whole point: the check reads a value the running cycle itself
 * mutates, so the check is only as good as the moment it happens to land. A single
 * consumer has no such moment — it cannot be in the loop twice, and it does not care
 * what status anyone else is reading.
 *
 * A lock would also have fixed the overlap, but it buys mutual exclusion and not
 * coalescing, and building coalescing on top of one is how the previous two-mechanism
 * design produced a bug. One mechanism here.
 *
 * ## Outcome contract
 *
 * [request] suspends until the completed-cycle count advances and returns a
 * completed outcome. Requests that arrive during a cycle also leave at most one
 * follow-up signal in the channel. Waiting callers can observe the completion
 * of the running cycle while the follow-up continues.
 *
 * ## The account-switch barrier
 *
 * [withExclusiveCycle] is the one operation here that is not a plain request: it
 * holds the cycle still while an account is replaced. The reason is a race, not a
 * preference.
 *
 * A request that arrives during a cycle leaves a follow-up behind, and the
 * requester is answered with the cycle that was already running. So a caller that
 * asked for a cycle and then went on to erase the account it was signed in to had
 * **not** waited for the work: the follow-up was still queued, and it ran while —
 * or after — the erase. A cycle that runs after the erase reads the incarnation
 * the erase has just rotated, so the guard that rejects work captured before the
 * erase does not reject it, and the departing account's documents come back.
 *
 * The barrier closes that race from the only place that can: the coordinator owns
 * the cycle, so the coordinator is what holds it still. The barrier waits for the
 * cycle that was already running, serves every request that was queued before it
 * with its own final cycle — the same push and the same pull, under the session
 * that owns them — and keeps the cycle still until the operation that asked for
 * the barrier has finished.
 *
 * It is a gate, not a flag: a request that arrives while the barrier is held
 * cannot start a cycle, because the cycle it would start has to take the gate
 * first, and the gate is taken.
 */
internal class SyncCoordinator(
    private val runCycle: suspend () -> SyncOutcome,
    private val scope: AutoCloseableCoroutineScope,
    /**
     * Resolves the pull-handler bootstrapper before the first cycle.
     *
     * Nothing in the graph asks for `SyncBootstrapper`, and a Koin singleton is
     * created only when something does. Without this the bootstrapper is never
     * instantiated, no per-type handler is registered, and every pulled event is
     * dropped as an unknown type with the cursor held back.
     *
     * A provider rather than a constructor argument: the bootstrapper reaches
     * the repositories, and the repositories reach the sync facade, so resolving
     * it while the graph is being built re-enters the facade's own factory.
     */
    private val bootstrap: () -> Unit = {},
    private val log: Logger = Logger.withTag("SyncCoordinator"),
) {
    /**
     * Conflated: `trySend` on a channel that already holds a pending signal replaces
     * it, so N requests during a cycle leave exactly one follow-up.
     *
     * The signal carries the epoch it was sent in, so the consumer can tell a request
     * that an account switch has already served from one that came after it.
     */
    private val triggers = Channel<Long>(Channel.CONFLATED)

    /**
     * Count of completed cycles. A requester captures the current value, then waits
     * for it to advance — which happens once per cycle the consumer runs, including
     * the follow-up that absorbed its own request.
     */
    private val completedCycles = MutableStateFlow(0L)

    private val lastOutcome = MutableStateFlow<SyncOutcome?>(null)

    /**
     * Ownership of the cycle.
     *
     * The consumer takes the gate before it runs a cycle, and the account-switch
     * barrier holds it for as long as it keeps the cycle still. Two cycles can
     * therefore never overlap: the gate is the only way in, and there are two
     * holders — the consumer and the barrier — and they exclude each other.
     *
     * The gate is fair: waiters are served in the order they arrived. That is what
     * makes the barrier's wait for the running cycle the *first* wait: a barrier
     * that arrives while a cycle runs is served before the follow-up that cycle
     * left behind, so the follow-up is served by the barrier's own final cycle
     * rather than by a cycle of its own.
     */
    private val cycleGate = Mutex()

    /**
     * The epoch of the account-switch barrier.
     *
     * Bumped when the barrier starts. A request that was sent before the bump is
     * served by the barrier's own final cycle — the same push and the same pull,
     * under the same session — so the consumer drops it instead of running it
     * afterwards, when the session it was made under is gone.
     */
    private val barrierEpoch = MutableStateFlow(0L)

    /** Whether the coordinator was closed. */
    private val closed = MutableStateFlow(false)

    init {
        scope.launch {
            for (signal in triggers) {
                cycleGate.withLock {
                    if (signal >= barrierEpoch.value) {
                        runCycleAndRecord()
                    } else {
                        // The request was made before an account switch, and the
                        // switch's own final cycle has served it. Running it now would
                        // be a cycle under a session that no longer exists.
                        log.d { "A cycle request from before an account switch was served by the switch's own cycle" }
                        // The requester is still waiting for a cycle to complete, and
                        // none is coming: the count moves so that the waiter is
                        // released rather than left suspended forever.
                        recordCompletion()
                    }
                }
            }
        }
    }

    /**
     * Requests a sync cycle and suspends until a cycle has completed after this call.
     *
     * @return that cycle's outcome, or [SyncOutcome.NothingToDo] if the coordinator was
     *   closed while waiting.
     */
    suspend fun request(): SyncOutcome {
        val seen = completedCycles.value
        // The epoch is read after the counter, and that order is load-bearing: a
        // request that predates the barrier is then certainly older than the
        // barrier's own final cycle, and that cycle is what releases the waiter.
        val epoch = barrierEpoch.value
        if (!triggers.trySend(epoch).isSuccess) {
            return SyncOutcome.NothingToDo
        }
        return awaitCycleAfter(seen)
    }

    /**
     * Holds the cycle still while an operation that destroys an account runs.
     *
     * The barrier is the coordinator's own answer to a race that no caller can close
     * from the outside: the coordinator owns the cycle, so only the coordinator can
     * promise that no cycle runs between a delivery and the erase that follows it.
     *
     * What it does, in order:
     *
     * 1. Waits for the cycle that was already running. The gate is fair, so a
     *    barrier that arrives during a cycle is served before the follow-up that
     *    cycle left behind.
     * 2. Bumps the epoch, so a request that was queued before the barrier is served
     *    by the barrier's own final cycle rather than by a cycle of its own — a
     *    cycle that would run under a session the operation is about to replace.
     * 3. Runs one final cycle under the session that is current at this moment, and
     *    hands its outcome to [block]. That is the departing account's delivery: the
     *    same push and the same pull every other cycle runs, under the session that
     *    owns the work.
     * 4. Keeps the cycle still until [block] returns, and releases it afterwards —
     *    whether [block] succeeded, failed, or was cancelled.
     *
     * @param block the operation that destroys the account. It receives the outcome
     *   of the final cycle and decides what to do with it; a delivery that failed
     *   means the account must not be erased.
     * @return whatever [block] returns.
     */
    suspend fun <T> withExclusiveCycle(block: suspend (delivery: SyncOutcome) -> T): T =
        cycleGate.withLock {
            barrierEpoch.value += 1
            val delivery = runFinalCycle()
            block(delivery)
        }

    /**
     * Closes the trigger channel. In-flight waiters are released with `Skipped`
     * rather than left suspended forever.
     */
    fun close() {
        closed.value = true
        triggers.close()
        // Release anyone waiting on a cycle that will now never come. `first` sees
        // the new value and returns; the id being MAX_VALUE cannot be reached by
        // the counter, so this is unambiguous.
        completedCycles.value = CLOSE_SENTINEL
    }

    private suspend fun awaitCycleAfter(seen: Long): SyncOutcome {
        val completed = completedCycles.first { it > seen }
        if (completed == CLOSE_SENTINEL) {
            return SyncOutcome.NothingToDo
        }
        return lastOutcome.value ?: SyncOutcome.NothingToDo
    }

    /**
     * Runs one cycle and records what it did.
     *
     * The counter lives here so that the consumer and the barrier record a cycle in
     * the same way: a waiter is released by any cycle that completed after it asked,
     * whichever of the two ran it.
     */
    private suspend fun runCycleAndRecord(): SyncOutcome {
        val outcome = runCycleCatching()
        lastOutcome.value = outcome
        recordCompletion()
        return outcome
    }

    /**
     * Moves the completed-cycle counter on.
     *
     * The close sentinel lives on this counter, so the counter must not move past
     * it: `Long.MAX_VALUE + 1` wraps to `Long.MIN_VALUE`, and a waiter that reads
     * the wrapped value sees a number that is not "after" the one it waits for.
     * Such a waiter parks forever in a coordinator that is already closed and will
     * never run another cycle - the opposite of what the close promised it.
     */
    private fun recordCompletion() {
        if (completedCycles.value != CLOSE_SENTINEL) {
            completedCycles.value += 1
        }
    }

    /**
     * The final cycle of an account switch: one cycle, in the coordinator's own
     * scope, under the session that is current at this moment.
     *
     * A closed coordinator has no cycle to give: the switch is refused rather than
     * erased on the word of a cycle that cannot run.
     *
     * The cycle must not outlive the barrier. A switch that is cancelled has to stop
     * its cycle and wait for it to stop before the gate is released: a cycle that is
     * still running while the account is erased is the very race the barrier exists
     * to close. The stop happens in a `finally`, under [NonCancellable], so it also
     * happens on the way out of a cancelled call — and the cancellation itself travels
     * on to the caller, because a cancelled switch is not a refused one.
     */
    private suspend fun runFinalCycle(): SyncOutcome {
        if (closed.value) return SyncOutcome.NothingToDo
        val cycle = scope.async { runCycleAndRecord() }
        return try {
            cycle.await()
        } finally {
            withContext(NonCancellable) { cycle.cancelAndJoin() }
        }
    }

    /**
     * Runs one cycle, converting an escaping exception into a failed outcome.
     *
     * A throw here would kill the consumer coroutine and every later request would
     * wait for a cycle that never arrives — a silent permanent stop of all sync,
     * which is what happens to the delay loop when a cycle throws.
     *
     * The outcome is [SyncOutcome.CouldNotStart], not a [SyncOutcome.Completed] with the same
     * error in both phases. The exception came from somewhere inside the cycle and
     * this function cannot know where, so the only honest claim is that the cycle did
     * not complete; claiming a push and a pull both failed asserted that work had run
     * and failed when it may never have started.
     */
    @Suppress("TooGenericExceptionCaught") // a cycle may throw anything; the consumer must outlive it
    private suspend fun runCycleCatching(): SyncOutcome =
        try {
            bootstrap()
            runCycle()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e(e) { "Sync cycle threw; continuing" }
            SyncOutcome.CouldNotStart(e.toAppError())
        }

    private companion object {
        /**
         * The value the completed-cycle counter takes when the coordinator is closed.
         *
         * It is the largest value a `Long` holds, so no cycle can ever count up to
         * it - which is what makes it unambiguous - and the counter must stop there:
         * one more increment would wrap it to the smallest value a `Long` holds, and
         * a waiter that reads that value would wait for a cycle that cannot come.
         */
        const val CLOSE_SENTINEL = Long.MAX_VALUE
    }
}
