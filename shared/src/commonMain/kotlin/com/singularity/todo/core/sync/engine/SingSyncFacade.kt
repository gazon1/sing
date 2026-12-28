package com.singularity.todo.core.sync.engine

import com.singularity.todo.core.sync.PullSummary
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
 * vocabulary — [SingSyncOutcome], [SingPushSummary] and the pull summary the app
 * already speaks — and it is the only thing feature code is allowed to talk to.
 *
 * The push summary of the facade is a type of its own, and not the legacy
 * `PushSummary`: the legacy type cannot say that a number is unknown, and the engine
 * does not back three of the numbers the legacy type carries — see [SingPushSummary].
 * The legacy type itself is left exactly as it is: the legacy runtime speaks it, and
 * that runtime stays in production until the cutover (#3752, #4023).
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
    data class Ran(val push: SingPushSummary?, val pull: PullSummary?) : SingSyncOutcome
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
                push = push?.toSingPushSummary(),
                pull =
                    pull?.let {
                        PullSummary(received = it.received, applied = it.applied, dropped = it.dropped)
                    },
            )
        }
    }

/**
 * The push of one cycle, in the application's own words.
 *
 * ## Why this is not the app's [com.singularity.todo.core.sync.PushSummary]
 *
 * The legacy runtime's summary cannot say "the number is not known": every count in
 * it is an `Int`, and a zero in it is a claim — "nothing was lost", "nothing is
 * pending". The published engine cannot back three of those claims:
 *
 * - it does not report a lost race at all, so the app has no number for
 *   [lost];
 * - it does not report a superseded patch as a number either — it settles the
 *   conflict and writes it down in the diagnostics — so the app has no number for
 *   [superseded];
 * - it does not *measure* the claims it releases: every path of the engine's
 *   summary sets `releasedClaims` to zero, including the paths that lose the scope
 *   and release the claims in the `finally` of the lease-guarded run. So the
 *   engine says "zero" where the truth is "the claims of that batch were released".
 *
 * A zero that the library does not back is a lie about a user's work: it says
 * "nothing is pending" about records that are still queued, and it says "nothing
 * was lost" about a race the engine never counted. So the counts the engine does
 * not back are **null** here, and the difference between "the number is zero" and
 * "the number is not known" survives the translation.
 *
 * The legacy summary itself is left exactly as it is: the legacy runtime speaks it,
 * and the type belongs to a runtime that is still in production until the cutover
 * (#3752, #4023). The facade answers with its own type because it cannot answer
 * honestly in the legacy one's.
 *
 * @property processed the records the push phase handled.
 * @property succeeded the records the server accepted.
 * @property failed the records the server did not accept and that keep their
 *   identity — the ones that will be offered again.
 * @property discarded the records the server answered and this device declined to
 *   act on.
 * @property lost the patches whose every field lost a per-field race on the
 *   server; null when the engine does not report it, which is every cycle of
 *   engine v1.0.0.
 * @property superseded the patches the server confirmed whose local outbox row was
 *   already gone; null when the engine does not report it, which is every cycle of
 *   engine v1.0.0.
 * @property pending the outgoing changes that are still queued; null when the
 *   engine cannot say the number — which is every cycle of engine v1.0.0, because
 *   the claims it releases are not counted.
 */
data class SingPushSummary(
    val processed: Int,
    val succeeded: Int,
    val failed: Int,
    val discarded: Int,
    val lost: Int?,
    val superseded: Int?,
    val pending: Int?,
)

/**
 * The engine's push summary as the app's.
 *
 * The mapping is a translation of counts, and of what the engine does not count.
 * Every count the engine measures is carried over as it is:
 *
 * - `processed` is the records the phase handled;
 * - `accepted` is the records the server took, and it is the app's `succeeded`;
 * - `retried` is the records that keep their identity and will be offered again,
 *   and it is the app's `failed` — a record the server refused is not done, and it
 *   is not gone either;
 * - `deadLettered` is the records that were shelved, and it is the app's
 *   `discarded`.
 *
 * The engine's `releasedClaims` is **not** used as a counter. In v1.0.0 it is not a
 * measurement: every construction site of the engine's summary sets it to zero,
 * including the paths that lose the scope and release the claims in the `finally`
 * of the lease-guarded run. So the engine says "zero" where the truth is "the
 * claims of that batch were released without a settlement". Adding it to `failed`
 * would say that records failed that the server never refused; adding it to
 * `pending` would say that a number is exact when one of its two sources is not
 * measured at all.
 *
 * So the claims that were released are counted nowhere, and what the app reports
 * about them is: nothing. The count of released claims is unknown, and the number
 * that would carry it — [SingPushSummary.pending] — is null.
 *
 * The two counts the engine does not report at all — [SingPushSummary.lost] and
 * [SingPushSummary.superseded] — are null for the same reason. The engine settles a
 * conflict and records it in the diagnostics; the summary carries no number for it.
 */
private fun EnginePushSummary.toSingPushSummary(): SingPushSummary =
    SingPushSummary(
        processed = processed,
        succeeded = accepted,
        failed = retried,
        discarded = deadLettered,
        // The engine does not report a lost race, and it does not count the
        // conflicts it settles. Both stay unknown rather than zero.
        lost = null,
        superseded = null,
        // The claims that were released are not counted by the engine, so the
        // number of the records that are still queued is not known either.
        pending = null,
    )
