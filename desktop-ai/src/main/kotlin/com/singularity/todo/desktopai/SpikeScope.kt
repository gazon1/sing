package com.singularity.todo.desktopai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The scope the spike's tools read the active profile through.
 *
 * The spike needs a scope for one reason only: the application's own tools ask
 * for one, and the spike runs those tools unchanged. Nothing in the spike owns a
 * coroutine of its own beyond that.
 *
 * The scope runs on **virtual threads**, which is the thread model Spring's agent
 * graph uses for its own nodes: a run that is cancelled interrupts the thread
 * that is inside the tool, and the tool notices. A scope on a different thread
 * model would make the spike measure something the application would not do.
 */
class SpikeScope : AutoCloseable {
    private companion object {
        /**
         * How long [close] waits for the threads the scope owns to finish.
         *
         * The wait is bounded on purpose: a shutdown that may block forever is a
         * shutdown nobody can reason about. The bound is short enough to keep a
         * stuck run from hanging the caller, and long enough for a task that
         * notices its interrupt to finish.
         */
        const val SHUTDOWN_TIMEOUT_SECONDS = 5L
    }

    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()

    /** The scope the tools read the active profile through. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * Whether the threads the scope owns are gone.
     *
     * This is the fact a close has to establish, and it is what the scope's own
     * tests read: a scope that says it is closed has to have no thread left.
     */
    internal val terminated: Boolean get() = executor.isTerminated

    /** Whether the shutdown has already been started. */
    private val closed = AtomicBoolean(false)

    /** The failure of the first close, kept so that every later close says the same thing. */
    private val failure = AtomicReference<SpikeScopeShutdownException?>(null)

    /**
     * Cancels the scope, stops the threads it owns, and waits for them to finish.
     *
     * The wait is the point of this method. `shutdownNow()` only *asks* the
     * executor to stop: it interrupts the threads that are running and drops the
     * tasks that are queued, and it returns before any of them has finished. A
     * close that returns at that moment proves nothing — the task it owns may
     * still be running, and the caller has no way to tell.
     *
     * So the close waits for the executor to terminate, with a bound. When the
     * bound passes, the failure is reported instead of being hidden: a shutdown
     * that did not happen is not a shutdown that succeeded. The same is true of
     * an interrupt of the calling thread — the wait ends at once, the interrupt
     * status of the caller is restored, and the close fails.
     *
     * Closing twice is safe. The second call finds the shutdown already done and
     * reports the same outcome the first one did.
     *
     * @throws SpikeScopeShutdownException when the threads did not stop in time,
     *   or when the wait was interrupted.
     */
    override fun close() {
        failure.get()?.let { throw it }
        if (closed.compareAndSet(false, true)) {
            scope.cancel()
            executor.shutdownNow()
        }
        awaitTermination()
    }

    /**
     * Waits for the executor to terminate, and turns every way of not getting
     * there into a reported failure.
     */
    private fun awaitTermination() {
        val stopped =
            try {
                executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (interrupted: InterruptedException) {
                // The JDK clears the interrupt status when it throws this, so the
                // status is restored before the failure is reported: the caller
                // asked to be interrupted and still has to learn that the close
                // did not finish.
                Thread.currentThread().interrupt()
                throw remember(
                    SpikeScopeShutdownException(
                        "interrupted while waiting for the spike's threads to stop",
                        interrupted,
                    ),
                )
            }
        if (!stopped) {
            throw remember(
                SpikeScopeShutdownException(
                    "the spike's threads did not stop within $SHUTDOWN_TIMEOUT_SECONDS seconds",
                ),
            )
        }
    }

    /** Keeps the failure, so that a second close reports the same one. */
    private fun remember(failure: SpikeScopeShutdownException): SpikeScopeShutdownException {
        this.failure.set(failure)
        return failure
    }
}

/**
 * The spike's threads did not stop.
 *
 * It is thrown instead of a warning because a close that cannot prove the
 * threads are gone must not look like a close that proved they are.
 */
class SpikeScopeShutdownException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
