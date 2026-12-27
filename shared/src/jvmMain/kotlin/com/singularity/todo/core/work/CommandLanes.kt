package com.singularity.todo.core.work

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.observability.CrashReportingPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The lanes of the commands: one queue per job id.
 *
 * ## What a lane is
 *
 * A lane is a queue of *commands*, not a queue of work: the work itself is scheduled by the
 * backend, and the lane only decides in which order the backend is asked to do things. The
 * lanes of different job ids never touch each other, so a slow job never delays another one.
 *
 * ## Why the lanes are dropped
 *
 * A lane that ran out of commands gives its place back, so the state of a job id nobody uses
 * any more does not outlive the work it ordered.
 */
internal class CommandLanes(
    private val scope: CoroutineScope,
    private val logger: Logger,
    private val crashReporter: CrashReportingPort,
    private val acceptsCommands: () -> Boolean,
    private val onFailure: (Throwable) -> Unit,
) {
    /** One lane per job id. */
    private val lanes = HashMap<String, CommandLane>()

    /**
     * The lock of the lanes.
     *
     * A lane is created, used and dropped under this lock, so a command never lands in a lane
     * that has just been removed — and two commands of one id never end up in two lanes.
     */
    private val laneLock = Any()

    /**
     * Puts a command into the lane of its job id.
     *
     * The submission happens on the calling thread, so the order of the lanes is the order of
     * the public calls - not the order the dispatcher happens to run them in.
     */
    fun submit(
        jobId: String,
        command: suspend () -> Unit,
    ) {
        // A lane whose scope is gone cannot run anything: the command would sit in the
        // queue forever and the application would believe the job is scheduled while
        // nothing is armed. So a command that cannot be run is refused *and reported*.
        if (!acceptsCommands()) {
            refuse(jobId)
            return
        }
        val lane =
            synchronized(laneLock) {
                val existing = lanes[jobId]
                if (existing != null) {
                    existing
                } else {
                    CommandLane(
                        jobId = jobId,
                        scope = scope,
                        execute = { block ->
                            runCatchingCancellable { block() }.onFailure { failure ->
                                onFailure(failure)
                            }
                        },
                        lock = laneLock,
                        onIdle = { idle -> lanes.remove(jobId, idle) },
                    ).also { lanes[jobId] = it }
                }
            }
        if (!lane.submit(command)) {
            refuse(jobId)
        }
    }

    /** Reports a command the scheduler could not accept. */
    private fun refuse(jobId: String) {
        logger.e { "the scheduler is closed; the command for '$jobId' was not accepted" }
        crashReporter.report(
            IllegalStateException("The background scheduler is closed; the command for '$jobId' was not accepted."),
            "background_job.command_rejected",
        )
    }

    /**
     * How many job ids currently hold a serialization state.
     *
     * A lane that ran out of commands is dropped, so a job id that is never used again does
     * not keep an entry alive for the lifetime of the process. The number is a resource
     * measure, not a behaviour: it exists for the test that watches the lanes go away.
     */
    fun activeLaneCount(): Int = synchronized(laneLock) { lanes.size }

    /**
     * Waits until every command of [jobId] that was queued before this call has run.
     *
     * The seam a test observes the ordering through: the port's methods are not suspending,
     * so a test that wants to see the effect of a call has to be able to wait for it.
     */
    suspend fun awaitIdle(jobId: String) {
        val lane = synchronized(laneLock) { lanes[jobId] } ?: return
        val idle = CompletableDeferred<Unit>()
        if (!lane.submit { idle.complete(Unit) }) return
        idle.await()
        // The lane gives its place back *after* the command it just ran, so waiting for
        // the command alone would be waiting for the wrong moment: the entry of the job
        // id is still there for a moment after the last command finished.
        lane.awaitDrained()
    }
}

/**
 * The lane of one job id.
 *
 * A lane is a queue of *commands*, not a queue of work: the work is scheduled by the
 * backend, and the lane only decides in which order the backend is asked to do things.
 * It lives in the injected scope, so cancelling the owner cancels the lane with it.
 */
internal class CommandLane(
    private val jobId: String,
    private val scope: CoroutineScope,
    private val execute: suspend (suspend () -> Unit) -> Unit,
    private val lock: Any,
    private val onIdle: (CommandLane) -> Unit,
) {
    private val commands = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    /** Completed when the lane has given its place back. */
    private val drained = CompletableDeferred<Unit>()

    private val started = AtomicBoolean(false)

    /** The commands that were submitted and are not finished yet. */
    private val pending = AtomicInteger(0)

    /** Whether the lane still accepts commands. */
    private val finished = AtomicBoolean(false)

    /**
     * Puts a command into the lane.
     *
     * The runner starts with the first command: a lane nobody uses costs nothing, and the
     * commands of one id keep the order they were submitted in. The count of the commands
     * and the removal of an idle lane happen under the lock, so a command can never land in
     * a lane that is on its way out.
     *
     * The answer says whether the command was accepted: a lane whose scope is gone cannot
     * run anything, and a command nobody runs is a schedule that silently does not exist.
     */
    fun submit(command: suspend () -> Unit): Boolean {
        synchronized(lock) {
            if (finished.get()) return false
            pending.incrementAndGet()
            if (started.compareAndSet(false, true)) {
                scope.launch(CoroutineName("bg-lane-$jobId")) {
                    while (true) {
                        val queued = commands.receive()
                        var idle = false
                        try {
                            execute { queued() }
                        } finally {
                            idle =
                                synchronized(lock) {
                                    pending.decrementAndGet()
                                    if (pending.get() == 0) {
                                        // Nothing is left for this id: the lane gives its
                                        // place back, so the state of an id nobody uses any
                                        // more does not outlive the work it ordered.
                                        finished.set(true)
                                        onIdle(this@CommandLane)
                                        drained.complete(Unit)
                                        true
                                    } else {
                                        false
                                    }
                                }
                        }
                        if (idle) return@launch
                    }
                }
            }
            return commands.trySend(command).isSuccess
        }
    }

    /** Waits until the lane has no command left and has given its place back. */
    suspend fun awaitDrained() {
        drained.await()
    }
}
