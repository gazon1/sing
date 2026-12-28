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
     *
     * The pull summary carries the counts of the pull and not its status. The engine
     * ends a pull in one of four states - committed, held, scope gone or failed - and
     * the app's summary has no field for them: the counts of a held pull are the
     * counts of the pages it did commit, and reading them without the status would
     * say "the events are stored" about a pull that stopped halfway. The status
     * itself lives in the engine's diagnostics, which is where the reason for it is
     * as well; nothing here is invented to fill the gap.
     *
     * ## Why the status is not translated here
     *
     * The engine's pull result does carry the status and a reason code, so this
     * could translate them - and the app's summary is a type it cannot carry them
     * in. The app's `PullSummary` has three count fields and no more, and that
     * shape is pinned: the legacy runtime speaks the same type, and the gate
     * `ApplyOutcomeArmsTest` reads the declaration of that summary and fails when a
     * field is added to it. A status field is not a field the pull path cannot
     * produce - the engine does produce one - but adding it would change a type the
     * legacy runtime owns, and that is not this change's to make.
     *
     * Nothing in the app branches on the status today, and that is a checked fact
     * rather than an assumption. The composition is not in the production graph
     * (#3752), so this outcome has no production caller at all; the app's own sync
     * path reads the legacy result, and the one production caller of a pull result
     * asks the result whether it *failed*, never which state the pull ended in.
     * The status is therefore not lost - the engine reports the pull as a typed
     * diagnostic (stage `PULL`, an outcome and a reason code) and
     * `AppSyncDiagnostics` writes it down - it is simply not something the app's
     * own words have a place for yet.
     *
     * When the cutover comes, the caller that today reads `outcome.pull.isFailure`
     * will need the engine's `FAILED` in the app's words: with the engine a failed
     * pull is a pull result that carries the status, not an exception. That is a
     * change of the app's own contract, and it belongs to the cutover (#3752,
     * #4023) - where it can be decided together with the caller - rather than being
     * added here, where no caller would read it.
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
                pull =
                    pull?.let {
                        PullSummary(received = it.received, applied = it.applied, dropped = it.dropped)
                    },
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
 *
 * ## The count of released claims, and what it is not
 *
 * The engine's summary has a field for the claims that were released without a
 * settlement — `releasedClaims`, "the number of claims that were released without a
 * settlement, for example because the cycle was cancelled or the scope was lost"
 * (`io.github.gazon1.syncengine.engine.PushSummary`, v1.0.0). The facade adds that
 * number to `failed` and to `pending`, because a released claim keeps its identity
 * and stays queued.
 *
 * In v1.0.0 that number is **not a measurement**. Every construction site of the
 * engine's summary sets it to zero — the run itself ends with `releasedClaims = 0`,
 * and the paths that lose the scope return `PushSummary(claimed.size, 0, 0, 0, 0)` —
 * while the claims themselves *are* released: the run releases them in the `finally`
 * of the lease-guarded block. So the engine says "zero" where the truth is "the
 * claims of that batch were released without a settlement".
 *
 * The engine's API cannot say "not measured": the field is a non-null `Int`, so
 * there is no value in it that means "the engine does not count this". The app
 * cannot tell the two apart either, so it does not claim either: the app's summary
 * carries no count of released claims of its own, and the facade does not count the
 * released claims here — a number the library does not report is not invented at
 * the facade, the same rule that keeps `lost` and `superseded` at zero. What the
 * app reports is the engine's own arithmetic: `failed` and `pending` are the engine's
 * `retried` plus the engine's `releasedClaims`, which is zero today and contributes
 * nothing.
 *
 * The minimal change is on the library's side and it is not this PR's to make: the
 * engine has to make the absence expressible — a nullable `releasedClaims` (null
 * meaning "not measured") or a count that is true — and only then can the app
 * carry an unknown value of its own (a nullable field on the app's `PushSummary`,
 * which the legacy runtime shares and which must stay untouched until the cutover
 * gives it a reader). Until the engine can say it, the app says nothing.
 *
 * ## The two counts that stay at zero
 *
 * [PushSummary.lost] and [PushSummary.superseded] describe two things the engine's
 * summary does not report: a patch whose every field lost a per-field race on the
 * server, and a patch the server confirmed whose local outbox row was already gone.
 * The engine settles a conflict - the outcome of a patch that lost the optimistic
 * concurrency race - and records it in the diagnostics as a superseded outcome with
 * the reason `conflict`, but its summary carries no number for it. So there is
 * nothing here to translate: the two counts stay at zero, and the conflict itself is
 * visible in the diagnostics rather than in the summary.
 *
 * This is the difference between "the number is zero" and "the number is not known":
 * the engine reports neither, so the app claims neither. A field the library cannot
 * speak is not filled with a guess here - it stays the gap it is.
 */
private fun EnginePushSummary.toPushSummary(): PushSummary =
    PushSummary(
        processed = processed,
        succeeded = accepted,
        failed = retried + releasedClaims,
        discarded = deadLettered,
        lost = 0,
        superseded = 0,
        pending = retried + releasedClaims,
    )
