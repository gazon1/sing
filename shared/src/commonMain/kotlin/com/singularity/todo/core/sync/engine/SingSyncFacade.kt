package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.sync.PullSummary
import com.singularity.todo.core.sync.PushSummary
import io.github.gazon1.syncengine.engine.SyncCycleResult
import io.github.gazon1.syncengine.engine.PushSummary as EnginePushSummary

/**
 * The application's face of the published engine.
 *
 * ## Why the app needs a face of its own
 *
 * The engine is a published library: its types are its own, they change when the
 * library changes, and they say nothing about this application. Feature code that
 * imported them would be coupled to a version of a library the app does not own, and
 * the coupling would spread from the sync screen into the task screen and the note
 * screen, one call site at a time.
 *
 * So the app puts a face in front of the engine: the facade. It answers in the app's
 * vocabulary — [SingSyncOutcome] and the summaries the app already speaks — and it is
 * the only thing feature code is allowed to talk to.
 *
 * ## What the facade does not do
 *
 * It does not schedule. The engine owns the cycle, the coalescing and the
 * single-flight; the facade asks for a cycle and reports what the cycle did. The
 * scheduling policy — when a cycle is due — belongs to the app, and it stays there.
 */
class SingSyncFacade(private val cycles: SyncCycleRequester) {
    /**
     * Runs one cycle and reports what it did.
     *
     * The engine coalesces: a request that arrives while a cycle is running is
     * answered with the answer of the cycle that is running, and the caller learns
     * that its work was done rather than that it was refused.
     */
    suspend fun syncOnce(): SingSyncOutcome = cycles.requestCycle().toSingOutcome()
}

/**
 * The seam between the facade and the engine.
 *
 * It exists so that the facade can be exercised without an engine: the facade's job
 * is the translation of an outcome into the app's words, and that translation is
 * worth a test of its own.
 */
fun interface SyncCycleRequester {
    /** Runs one cycle and reports what the engine did. */
    suspend fun requestCycle(): SyncCycleResult
}

/**
 * What one cycle of the published engine did, in the application's own words.
 *
 * The three cases are three different facts, and the caller reacts to each of them
 * differently: there was no scope to work on, the request was absorbed by a cycle
 * that was already running, or the cycle ran and this is what it did.
 */
sealed interface SingSyncOutcome {
    /**
     * No cycle ran, because there was no scope to work on: signed out, or no profile.
     *
     * It is deliberately not "another sync was already running" — that is [Coalesced],
     * and the two call for different reactions.
     */
    data object NoScope : SingSyncOutcome

    /**
     * The request was absorbed by a cycle that was already running.
     *
     * The library has one word for a cycle that did not run, and it uses it for two
     * facts: a request that arrived while a cycle was running, and a cycle that ended
     * because the scope changed under it. The reason is in the engine's diagnostics,
     * not in the outcome - so a caller that has to tell the two apart reads the
     * diagnostics, and the outcome stays the library's word.
     */
    data object Coalesced : SingSyncOutcome

    /**
     * The cycle ran.
     *
     * A phase is null when it did not run: a cycle that held before the push has no
     * push summary, and reporting a zeroed one would say "nothing was sent" about a
     * push that never started.
     */
    data class Ran(val push: PushSummary?, val pull: PullSummary?) : SingSyncOutcome
}

/**
 * The engine's cycle result as the application's.
 *
 * The mapping is a translation of counts, not of behaviour: the engine decides what
 * the counts mean, and the app reports them in the words the app already uses.
 */
private fun SyncCycleResult.toSingOutcome(): SingSyncOutcome =
    when (this) {
        SyncCycleResult.NoScope -> {
            SingSyncOutcome.NoScope
        }

        SyncCycleResult.Coalesced -> {
            SingSyncOutcome.Coalesced
        }

        is SyncCycleResult.Ran -> {
            SingSyncOutcome.Ran(
                push = push?.toPushSummary(),
                pull = pull?.let { PullSummary(received = it.received, applied = it.applied, dropped = it.dropped) },
            )
        }
    }

/**
 * The engine's push summary as the app's.
 *
 * The two say the same thing in different words: the records the phase handled, the
 * ones the server accepted, the ones that keep their identity and are retried, and
 * the ones that were shelved. The records that were released without a settlement
 * are the ones that keep their identity too, so they are counted as retried: they
 * are still queued, and a queued record is what [PushSummary.pending] counts.
 */
private fun EnginePushSummary.toPushSummary(): PushSummary =
    PushSummary(
        processed = processed,
        succeeded = accepted,
        failed = retried,
        discarded = deadLettered,
        lost = 0,
        superseded = 0,
        pending = retried,
    )
