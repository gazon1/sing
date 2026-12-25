package com.singularity.todo.core.sync

/**
 * What one pulled event turned out to be.
 *
 * ## Why a classification and not a step
 *
 * The pull used to answer with a *step*: what the loop should do next. The step
 * carried the decision inside it — `Skipped` advanced the cursor, `Unappliable`
 * held it — so the meaning of each step had to be read off the loop that consumed
 * it, and the loop was the only place that knew.
 *
 * A classification is only the *fact*. What the fact means for the cursor and for
 * the counts is a separate question, and it has exactly one answer per fact: the
 * cursor-policy table ([PullCursorPolicyTable]). So the loop asks the table what to
 * do, and the table is the one place that says it.
 *
 * The classification also carries the reason, so that the error the pull reports
 * is the error the event produced rather than a guess made further down.
 */
internal sealed interface PullClassification {
    /**
     * The event was applied to the local store, and the shadow was refreshed with
     * what the server holds.
     */
    data object Applied : PullClassification

    /**
     * The account's snapshot already carries this event: it was committed before the
     * snapshot was read, so the snapshot holds the newer document. The change is in
     * the local store, courtesy of the snapshot.
     */
    data object Superseded : PullClassification

    /**
     * The event was not applied, and this build will not apply it later either —
     * but the feed must not stop for it. The cursor may pass it.
     *
     * Two facts land here: an event belonging to another profile, and an event the
     * handler refused in a way the sender will repair (see [ApplyOutcome.Skipped]).
     * The [reason] is set for the second and empty for the first, because the second
     * is worth a log line and the first is not.
     */
    data class SafeSkip(val reason: String? = null) : PullClassification

    /**
     * Not applied, and a later attempt might succeed. The cursor holds here, so the
     * event is delivered again on the next cycle.
     */
    data class TransientFailure(val reason: String? = null) : PullClassification

    /**
     * The event was delivered and this build cannot read it. The cursor holds: the
     * event is neither consumed nor discarded, and the server offers it again.
     */
    data class Unsupported(val reason: String) : PullClassification

    /**
     * The document arrived malformed. The event goes on the diagnostic shelf, and
     * the cursor holds before it whether the shelf write succeeds or not.
     */
    data class Corrupt(val reason: String) : PullClassification

    /**
     * The scope this pull belongs to is gone: its profile was deleted while the pull
     * was running.
     *
     * Nothing the pull writes can be kept — the shelf row, the shadow row and the
     * cursor all belong to a profile that no longer exists — so the pull stops here
     * rather than write into a namespace nobody reads.
     */
    data object ScopeGone : PullClassification
}

/**
 * Whether the cursor may pass an event.
 */
internal enum class PullCursorDecision {
    /** The event is behind us: the cursor may move past it. */
    Advance,

    /** The event is not dealt with: the cursor stays before it. */
    Hold,
}

/**
 * How an event is counted in the pull summary.
 */
internal enum class PullEventTally {
    /** The change is in the local store. */
    Applied,

    /** The change is not in the local store, and the feed carries on. */
    Dropped,

    /** Not counted either way: the pull stopped at this event. */
    NotCounted,
}

/**
 * What the cursor does with an event of a given classification, and how the event
 * is counted.
 */
internal data class PullCursorPolicy(val cursor: PullCursorDecision, val tally: PullEventTally)

/**
 * The cursor-policy table: one row per classification, saying what the cursor does
 * and how the event is counted.
 *
 * ## Why the table exists
 *
 * The loop used to answer these two questions itself, case by case, in the same
 * `when` that also decided which error to report. Three things then lived in one
 * place: the fact about the event, the effect on the cursor, and the effect on the
 * counts. A new classification had to be added in three places, and forgetting one
 * of them produced a pull that stopped at an event it should have passed, or that
 * passed an event it should have stopped at — both of which lose data or stall a
 * device, and neither of which a test would necessarily catch.
 *
 * So the fact and the effect are separated: the classification says what happened,
 * and this table says what happens to the cursor because of it. The table is the
 * only place that says it, and a classification that is not in it has no policy at
 * all — which is a compile-time fact rather than a silent default.
 *
 * ## The table
 *
 * | Classification      | Cursor  | Counted as |
 * |---------------------|---------|------------|
 * | Applied             | Advance | Applied    |
 * | Superseded          | Advance | Applied    |
 * | SafeSkip            | Advance | Dropped    |
 * | TransientFailure    | Hold    | Dropped    |
 * | Unsupported         | Hold    | Not counted|
 * | Corrupt             | Hold    | Not counted|
 * | ScopeGone           | Hold    | Not counted|
 *
 * Two rows are worth reading twice.
 *
 * *Superseded* counts as applied because the change *is* in the local store — the
 * snapshot put it there — and the cursor advances because the event is not needed
 * again: re-delivering it would put an older document on top of the snapshot's
 * newer one.
 *
 * *TransientFailure* counts as dropped but still holds the cursor. The event was
 * not applied, so saying so is honest; but it is not consumed, so the cursor stays
 * before it and the server offers it again.
 */
internal object PullCursorPolicyTable {
    /**
     * The policy for one classification.
     */
    fun forClassification(classification: PullClassification): PullCursorPolicy =
        when (classification) {
            PullClassification.Applied -> {
                PullCursorPolicy(PullCursorDecision.Advance, PullEventTally.Applied)
            }

            PullClassification.Superseded -> {
                PullCursorPolicy(PullCursorDecision.Advance, PullEventTally.Applied)
            }

            is PullClassification.SafeSkip -> {
                PullCursorPolicy(PullCursorDecision.Advance, PullEventTally.Dropped)
            }

            is PullClassification.TransientFailure -> {
                PullCursorPolicy(PullCursorDecision.Hold, PullEventTally.Dropped)
            }

            is PullClassification.Unsupported -> {
                PullCursorPolicy(PullCursorDecision.Hold, PullEventTally.NotCounted)
            }

            is PullClassification.Corrupt -> {
                PullCursorPolicy(PullCursorDecision.Hold, PullEventTally.NotCounted)
            }

            PullClassification.ScopeGone -> {
                PullCursorPolicy(PullCursorDecision.Hold, PullEventTally.NotCounted)
            }
        }
}
