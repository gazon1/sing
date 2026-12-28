package com.singularity.todo.core.sync.engine

import co.touchlab.kermit.Logger
import com.singularity.todo.core.platform.monoClockMillis
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.WallClock
import kotlin.time.Clock

/**
 * The application's observer of the published engine's diagnostics.
 *
 * ## What the engine's events are
 *
 * The engine reports the boundaries it owns: the cycle that started and how it ended,
 * the coordination decision, the claim, the push, the settlement, the pull, the apply
 * and the cursor commit. Each event carries a stage, an outcome, an optional elapsed
 * duration and a stable reason code, and nothing else — no payload, no credential, no
 * owner.
 *
 * So this class writes them down and does not interpret them. The interpretation is
 * the engine's, and a reader of the log is looking at the same vocabulary the engine
 * decided on.
 *
 * ## The observer cannot change a cycle
 *
 * The contract says the observer is observational, and the engine isolates an ordinary
 * failure of it. This class therefore does nothing that could fail a cycle: it writes
 * a line and returns.
 */
class AppSyncDiagnostics(private val log: Logger = Logger.withTag("SyncEngine")) : SyncDiagnostics {
    override fun record(event: SyncDiagnosticEvent) {
        log.d {
            "sync " + event.stage + " " + event.outcome +
                " cycle=" + (event.cycleId ?: "-") +
                " operation=" + (event.operationId ?: "-") +
                " reason=" + (event.reasonCode ?: "-") +
                " durationNanos=" + (event.durationNanos ?: -1L)
        }
    }
}

/**
 * The wall clock the engine stamps its persisted timestamps with.
 *
 * The engine writes the time of an outbox record and of a settled row, and that time
 * is the wall clock's: it is a moment in time, and it has to mean the same moment on
 * every device that reads it.
 */
class AppWallClock(private val clock: Clock) : WallClock {
    override fun nowEpochMillis(): Long = clock.now().toEpochMilliseconds()
}

/**
 * The monotonic clock the engine measures elapsed time with.
 *
 * The engine uses it for durations and deadlines, and never persists it: a wall clock
 * that jumps backwards must not be able to make a duration negative or a deadline
 * arrive early.
 *
 * The platform's monotonic source reads in milliseconds, so the nanoseconds the
 * contract asks for are those milliseconds. The resolution is the platform's, and the
 * engine's use of the clock — how long a stage took, and whether a deadline has passed
 * — does not need more than the platform's own.
 */
class AppMonotonicClock : MonotonicClock {
    override fun nowNanos(): Long = monoClockMillis * NANOS_PER_MILLISECOND

    private companion object {
        /** How many nanoseconds a millisecond is. */
        const val NANOS_PER_MILLISECOND: Long = 1_000_000L
    }
}
