package com.singularity.todo.core.sync

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The cursor-policy table, row by row.
 *
 * ## Why the table is pinned here
 *
 * The table is the one place that says what a classification does to the cursor and
 * to the counts. Every other part of the pull asks it, so a wrong row is a pull that
 * stops where it should not, or that passes where it should not — and the second one
 * loses data without a word.
 *
 * The rows are asserted one by one rather than as a set, because the interesting
 * property is not "these classifications exist" but "this classification holds the
 * cursor and that one advances it". A set assertion would pass for a table whose
 * rows were shuffled.
 */
@Tag("fast")
class PullCursorPolicyTableTest {
    @Test
    fun `an applied event advances the cursor and is counted as applied`() {
        val policy = PullCursorPolicyTable.forClassification(PullClassification.Applied)

        assertEquals(PullCursorDecision.Advance, policy.cursor)
        assertEquals(PullEventTally.Applied, policy.tally)
    }

    @Test
    fun `a snapshot-superseded event advances the cursor and is counted as applied`() {
        // The change is in the local store — the snapshot put it there — so it counts
        // as applied even though this pull did not apply it.
        val policy = PullCursorPolicyTable.forClassification(PullClassification.Superseded)

        assertEquals(PullCursorDecision.Advance, policy.cursor)
        assertEquals(PullEventTally.Applied, policy.tally)
    }

    @Test
    fun `a safe skip advances the cursor and is counted as dropped`() {
        val policy = PullCursorPolicyTable.forClassification(PullClassification.SafeSkip())

        assertEquals(PullCursorDecision.Advance, policy.cursor)
        assertEquals(PullEventTally.Dropped, policy.tally)
    }

    @Test
    fun `a transient failure holds the cursor and is counted as dropped`() {
        // The event was not applied, so saying so is honest — but it is not consumed,
        // so the cursor stays before it.
        val policy = PullCursorPolicyTable.forClassification(PullClassification.TransientFailure())

        assertEquals(PullCursorDecision.Hold, policy.cursor)
        assertEquals(PullEventTally.Dropped, policy.tally)
    }

    @Test
    fun `an unsupported event holds the cursor and is not counted`() {
        val policy = PullCursorPolicyTable.forClassification(PullClassification.Unsupported("too new"))

        assertEquals(PullCursorDecision.Hold, policy.cursor)
        assertEquals(PullEventTally.NotCounted, policy.tally)
    }

    @Test
    fun `a corrupt event holds the cursor and is not counted`() {
        val policy = PullCursorPolicyTable.forClassification(PullClassification.Corrupt("no document"))

        assertEquals(PullCursorDecision.Hold, policy.cursor)
        assertEquals(PullEventTally.NotCounted, policy.tally)
    }

    @Test
    fun `a scope that is gone holds the cursor and is not counted`() {
        val policy = PullCursorPolicyTable.forClassification(PullClassification.ScopeGone)

        assertEquals(PullCursorDecision.Hold, policy.cursor)
        assertEquals(PullEventTally.NotCounted, policy.tally)
    }
}
