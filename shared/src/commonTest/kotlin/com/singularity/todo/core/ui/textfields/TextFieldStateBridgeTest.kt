package com.singularity.todo.core.ui.textfields

import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The guards that keep a state-based field and a ViewModel-owned string in agreement.
 *
 * These are the rules the migration's bridge rests on, and they are the rules that keep a
 * keystroke from being reverted: a lagging upstream must not overwrite what the user is typing,
 * and a value the upstream already holds must not be written back to it.
 */
@Tag("fast")
class TextFieldStateBridgeTest {
    @Test
    fun pullIgnoresTheValueTheFieldJustHandedOut() {
        // The field pushed "abc" upstream; the upstream now holds "abc". Writing it back
        // would be a no-op at best, and at worst a cursor jump on every keystroke.
        assertFalse(shouldPullExternalText(externalText = "abc", lastEmitted = "abc", currentText = "abc"))
    }

    @Test
    fun pullAppliesAValueThatCameFromOutsideTheField() {
        // The upstream rewrote the title to something the field never sent.
        assertTrue(shouldPullExternalText(externalText = "rewritten", lastEmitted = "abc", currentText = "abc"))
    }

    @Test
    fun pullIgnoresAValueTheFieldAlreadyHolds() {
        // The upstream caught up on its own, without the field having pushed this value.
        assertFalse(shouldPullExternalText(externalText = "abc", lastEmitted = "", currentText = "abc"))
    }

    @Test
    fun pullAppliesWhenTheUpstreamClearedTheValue() {
        // The ViewModel cleared the field from the outside. That is a real change, not an echo.
        assertTrue(shouldPullExternalText(externalText = "", lastEmitted = "abc", currentText = "abc"))
    }

    @Test
    fun pullAppliesWhenTheUpstreamClearedASeededValue() {
        // The field was seeded with a loaded value and never edited. The upstream clearing
        // its own copy is a change from outside the field, so the field has to follow it —
        // otherwise the field keeps showing a title the app no longer holds.
        assertTrue(
            shouldPullExternalText(externalText = "", lastEmitted = "loaded title", currentText = "loaded title"),
        )
    }

    @Test
    fun pullIgnoresAValueTheUpstreamLaggedBehind() {
        // The user typed "abc" and then deleted back to "a"; both texts were pushed upstream.
        // An upstream that now hands back "abc" is behind, not rewriting — applying it would
        // undo the deletion the user just made with a value the app already moved past.
        assertFalse(
            shouldPullExternalText(
                externalText = "abc",
                lastEmitted = "a",
                currentText = "a",
                pushedGenerationByValue = PushLedger.of("abc" to 1L, "a" to 2L),
            ),
        )
    }

    @Test
    fun pullAppliesAValueTheFieldNeverPushed() {
        // The upstream rewrote the field to something the field never sent — not even
        // earlier, and not as its seed. That is a rewrite, and it must be applied.
        assertTrue(
            shouldPullExternalText(
                externalText = "rewritten",
                lastEmitted = "a",
                currentText = "a",
                pushedGenerationByValue = PushLedger.of("abc" to 1L, "a" to 2L),
            ),
        )
    }

    @Test
    fun pullAppliesAValueThatWasOnlyTheSeed() {
        // The seed came from the upstream, so the upstream holds that value by itself and
        // never received it as a push. Clearing it is a change from outside the field.
        assertTrue(
            shouldPullExternalText(
                externalText = "",
                lastEmitted = "abc",
                currentText = "abc",
                pushedGenerationByValue = PushLedger.of("abc" to 1L),
            ),
        )
    }

    @Test
    fun pullAppliesADeliberateRewriteEvenWhenTheFieldPushedThatValue() {
        // The upstream declares a rewrite: the value it sends is one the field pushed
        // earlier and has moved on from. Without the declaration the bridge would read
        // this as a lagging echo and keep the field's newer text — which is the wrong
        // winner when the upstream meant to replace the value.
        assertTrue(
            shouldPullExternalText(
                externalText = "abc",
                lastEmitted = "abcd",
                currentText = "abcd",
                pushedGenerationByValue = PushLedger.of("a" to 1L, "ab" to 2L, "abc" to 3L),
                isDeliberateRewrite = true,
            ),
        )
    }

    @Test
    fun pullSkipsADeliberateRewriteTheFieldAlreadyShows() {
        // A rewrite to the text the field already holds has nothing to write.
        assertFalse(
            shouldPullExternalText(
                externalText = "abcd",
                lastEmitted = "abcd",
                currentText = "abcd",
                pushedGenerationByValue = PushLedger.of("abcd" to 1L),
                isDeliberateRewrite = true,
            ),
        )
    }

    @Test
    fun pullStillIgnoresALaggingEchoWithoutTheDeclaration() {
        // The same value, without the rewrite declaration, stays an echo: the lagging
        // case must not be lost to the mechanism that rescues the deliberate one.
        assertFalse(
            shouldPullExternalText(
                externalText = "abc",
                lastEmitted = "abcd",
                currentText = "abcd",
                pushedGenerationByValue = PushLedger.of("a" to 1L, "ab" to 2L, "abc" to 3L),
            ),
        )
    }

    @Test
    fun pushSkipsTheValueTheUpstreamAlreadyHolds() {
        // The field was seeded from the upstream. Pushing the seed back would mark the
        // upstream dirty for a value it already has.
        assertFalse(shouldPushFieldText(fieldText = "abc", externalText = "abc"))
    }

    @Test
    fun pushSendsAnEditedValue() {
        assertTrue(shouldPushFieldText(fieldText = "abcd", externalText = "abc"))
    }

    @Test
    fun pushSendsAClearedValue() {
        // Clearing the field is an edit, and it has to reach the upstream or the upstream
        // keeps a value the user has deleted.
        assertTrue(shouldPushFieldText(fieldText = "", externalText = "abc"))
    }

    @Test
    fun pullIgnoresStaleEchoAfterManyLocalChanges() {
        // Bounded content-history guards can forget older pushed values; generation-based
        // tracking must still treat them as echoes when the upstream lags behind.
        val pushed =
            PushLedger().apply {
                for (i in 1..40) record("v$i", i.toLong())
            }
        assertFalse(
            shouldPullExternalText(
                externalText = "v1",
                lastEmitted = "v40",
                currentText = "v40",
                pushedGenerationByValue = pushed,
            ),
        )
    }

    @Test
    fun flushPushesThePendingEditWhenTheUpstreamIsBehind() {
        // The upstream still holds the value before the last keystroke — the field pushed
        // it, the upstream has not applied it yet. The edit is pending, and it must go
        // out when the field leaves the composition.
        assertTrue(
            shouldFlushOnDispose(
                fieldText = "abcd",
                externalText = "abc",
                pushedGenerationByValue = PushLedger.of("a" to 1L, "ab" to 2L, "abc" to 3L),
            ),
        )
    }

    @Test
    fun flushDoesNotResurrectADiscardedDraft() {
        // The upstream cleared the field from the outside — a discarded draft. Its value
        // is not one the field pushed, so the upstream is ahead, not behind, and the text
        // on screen is the text that was thrown away.
        assertFalse(
            shouldFlushOnDispose(
                fieldText = "abc",
                externalText = "",
                pushedGenerationByValue = PushLedger.of("a" to 1L, "ab" to 2L),
            ),
        )
    }

    @Test
    fun flushSkipsAValueTheUpstreamAlreadyHolds() {
        // Nothing is pending: the upstream already has this text.
        assertFalse(
            shouldFlushOnDispose(
                fieldText = "abc",
                externalText = "abc",
                pushedGenerationByValue = PushLedger.of("a" to 1L, "ab" to 2L, "abc" to 3L),
            ),
        )
    }

    @Test
    fun flushDeclinesWhenTheUpstreamNeverReceivedAPush() {
        // Content alone is ambiguous here: the upstream value was never pushed by this
        // field, which can mean either "user typed first char before any push landed" or
        // "upstream was replaced externally to the initial value". The dispose guard stays
        // conservative and does not push.
        //
        // Screens that must preserve a first unsaved character before an explicit
        // write/navigation flush on demand while the handle is still bound
        // (shouldFlushOnDemand / TextFieldFlush.flush). This test pins the conservative
        // dispose guard, not acceptance of data loss on save/back paths.
        assertFalse(
            shouldFlushOnDispose(
                fieldText = "a",
                externalText = "",
                pushedGenerationByValue = PushLedger(),
            ),
        )
    }

    @Test
    fun onDemandFlushSendsThePendingEdit() {
        // The upstream still holds the value before the last keystroke. The screen asks
        // for the push *now* — it is about to write the draft, and the write would
        // otherwise store the text from before the keystroke (#2724).
        assertTrue(
            shouldFlushOnDemand(
                fieldText = "abcd",
                externalText = "abc",
                isRewritePending = false,
            ),
        )
    }

    @Test
    fun onDemandFlushSkipsAValueTheUpstreamAlreadyHolds() {
        // The push already landed: there is nothing to send.
        assertFalse(
            shouldFlushOnDemand(
                fieldText = "abcd",
                externalText = "abcd",
                isRewritePending = false,
            ),
        )
    }

    @Test
    fun onDemandFlushDeclinesWhileTheUpstreamHoldsAReplacement() {
        // The upstream replaced the value and the field has not taken it yet: the field
        // is *behind*, and pushing what it holds would undo the replacement.
        assertFalse(
            shouldFlushOnDemand(
                fieldText = "abc",
                externalText = "rewritten",
                isRewritePending = true,
            ),
        )
    }

    @Test
    fun aStaticUpstreamThatWroteTheValueLeavesTheFieldBehind() {
        // A static upstream has no count to declare a replacement with, so the bridge
        // watches the upstream's own value: it holds something the field never pushed,
        // and it did not hold it before — the upstream wrote it itself.
        assertTrue(
            isStaticReplacementPending(
                externalText = "",
                lastExternalText = "abc",
                pushedGenerationByValue = PushLedger.of("abc" to 1L),
            ),
        )
    }

    @Test
    fun aStaticUpstreamThatEchoesAPushIsNotAReplacement() {
        // The upstream holds a value the field pushed: that is the echo of a push, or an
        // upstream that lags behind. The field is ahead, not behind.
        assertFalse(
            isStaticReplacementPending(
                externalText = "abc",
                lastExternalText = "",
                pushedGenerationByValue = PushLedger.of("abc" to 1L),
            ),
        )
    }

    @Test
    fun aStaticUpstreamThatHasNotMovedIsNotAReplacement() {
        // The upstream still holds what it held: the field holds the pending edit, and
        // that edit is what the flush has to send.
        assertFalse(
            isStaticReplacementPending(
                externalText = "abc",
                lastExternalText = "abc",
                pushedGenerationByValue = PushLedger.of("abc" to 1L),
            ),
        )
    }

    @Test
    fun onDemandFlushDeclinesWhileAStaticUpstreamHoldsAReplacement() {
        // The race the flush has to lose: the upstream cleared the draft from the outside,
        // the field has not taken the new value yet, and the flush would push the text
        // that was thrown away.
        assertFalse(
            shouldFlushOnDemand(
                fieldText = "abc",
                externalText = "",
                isRewritePending =
                    isStaticReplacementPending(
                        externalText = "",
                        lastExternalText = "abc",
                        pushedGenerationByValue = PushLedger.of("abc" to 1L),
                    ),
            ),
        )
    }

    @Test
    fun acknowledgedPushesArePrunedAndTheLedgerFreesItsMemory() {
        // The upstream echoes every push back. An echoed push has been applied, so it
        // cannot be mistaken for an external rewrite any more, and the ledger has no
        // reason to keep it: this is the case the budget exists for.
        val history = BridgeHistory(initialText = "", initialRevision = null)
        repeat(200) { i ->
            val text = "v$i-" + "x".repeat(100)
            history.recordPush(text)
            history.recordObservedExternal(text)
        }
        val chars = history.pushedGenerationByValue.characters
        assertTrue(
            chars <= PUSH_LEDGER_CHARACTER_BUDGET,
            "an acknowledged push must not stay in the ledger; the ledger held $chars chars",
        )
    }

    @Test
    fun unacknowledgedPushesAreKeptEvenOverTheBudget() {
        // The upstream never echoes anything back. The pushes are still in flight, and
        // an in-flight push that is forgotten would have its late echo read as an
        // external rewrite — the rewrite would then overwrite what the user is typing.
        // So the budget does not touch them.
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val texts = (1..200).map { "v$it-" + "x".repeat(100) }
        texts.forEach { history.recordPush(it) }
        val chars = history.pushedGenerationByValue.characters
        assertTrue(
            chars > PUSH_LEDGER_CHARACTER_BUDGET,
            "the pushes have to pass the budget for this test to say anything; they held $chars chars",
        )
        assertEquals(
            texts.size,
            history.pushedGenerationByValue.size,
            "an unacknowledged push must survive the budget",
        )
    }

    @Test
    fun theLedgerStaysUnderTheHardLimitAndKeepsTheNewestPush() {
        // A stretch in which nothing is ever acknowledged would let the ledger grow
        // without bound. The hard limit closes that: the oldest pushes go, the newest
        // stays — it is the one a lagging upstream is most likely to echo back.
        val history = BridgeHistory(initialText = "", initialRevision = null)
        var newest = ""
        repeat(1_000) { i ->
            newest = "v$i-" + "x".repeat(100)
            history.recordPush(newest)
        }
        val chars = history.pushedGenerationByValue.characters
        assertTrue(
            chars <= PUSH_LEDGER_HARD_CHARACTER_LIMIT,
            "the ledger held $chars chars; the hard limit is $PUSH_LEDGER_HARD_CHARACTER_LIMIT",
        )
        assertTrue(newest in history.pushedGenerationByValue, "the newest push must be retained")
    }

    @Test
    fun disposalFlushDoesNotResendOldValueWhenOwnedRewriteIsPending() {
        val history = BridgeHistory(initialText = "A", initialRevision = 0L)
        history.recordPush("A")
        // User typed B, bridge pushed it.
        history.recordPush("B")
        // No echo is observed: the upstream rewrote the value instead of acknowledging
        // the push, so both pushed values are still in the ledger and the content-only
        // guard can see that the upstream holds "A".
        history.lastEmitted = "B"
        // Upstream intentionally rewrites to A (previously pushed) with a new revision.
        history.lastRevision = 0L
        history.pendingRewriteText = "A"
        assertTrue(
            history.isRewritePending(fieldText = "B", externalText = "A", revision = 1L),
            "owned rewrite to a previously pushed value must be treated as pending rewrite",
        )
        assertFalse(
            shouldFlushOnDemand(fieldText = "B", externalText = "A", isRewritePending = true),
            "on-demand flush must not undo a pending owned rewrite",
        )
        assertTrue(
            shouldFlushOnDispose(
                fieldText = "B",
                externalText = "A",
                pushedGenerationByValue = history.pushedGenerationByValue,
            ),
            "content-only disposal guard would resend B, so disposal path must also check rewrite pending",
        )
        assertFalse(
            shouldFlushOnDisposal(
                fieldText = "B",
                externalText = "A",
                isRewritePending = true,
                pushedGenerationByValue = history.pushedGenerationByValue,
            ),
            "the disposal path must not resend B while the owned rewrite is pending",
        )
    }

    /**
     * The ledger's order is the order of the pushes.
     *
     * A value that is pushed again is in flight anew, so it must not be evicted as
     * one of the oldest pushes: its late echo would be read as an external rewrite
     * and would overwrite the newer text. The map the ledger keeps in keeps the old
     * slot of an existing key, so the ledger has to move the entry itself.
     */
    @Test
    fun aRePushedValueIsTheNewestEntryAndSurvivesTheEviction() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val repeated = "keep-me"
        history.recordPush(repeated)
        repeat(500) { i -> history.recordPush("v$i-" + "x".repeat(100)) }
        // Pushed again: the value is in flight anew.
        history.recordPush(repeated)
        repeat(300) { i -> history.recordPush("w$i-" + "x".repeat(100)) }

        assertTrue(
            repeated in history.pushedGenerationByValue,
            "a re-pushed value is the newest push and must not be evicted as the oldest one",
        )
    }

    /**
     * A paste of a large description is one value longer than the ledger's own limit.
     * Held as itself, it would put the ledger over the limit on its own — and the
     * limit would be a promise the ledger cannot keep.
     */
    @Test
    fun anOversizedValueIsHeldUnderABoundedFingerprint() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val oversized = "h".repeat(PUSH_LEDGER_HARD_CHARACTER_LIMIT + 1)
        history.recordPush(oversized)

        val chars = history.pushedGenerationByValue.characters
        assertTrue(
            chars <= PUSH_LEDGER_HARD_CHARACTER_LIMIT,
            "the ledger held $chars chars; the hard limit is $PUSH_LEDGER_HARD_CHARACTER_LIMIT",
        )
    }

    /**
     * The ledger's job is not to keep the value but to answer "did the field push this
     * value?". An oversized value must still be recognised, or its late echo is read
     * as an external rewrite and overwrites the newer text.
     */
    @Test
    fun anOversizedValueIsStillRecognisedAsTheFieldsOwnPush() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val oversized = "h".repeat(PUSH_LEDGER_HARD_CHARACTER_LIMIT + 1)
        history.recordPush(oversized)

        assertTrue(
            oversized in history.pushedGenerationByValue,
            "the field's own push must be recognised",
        )
        assertFalse(
            isStaticReplacementPending(
                externalText = oversized,
                lastExternalText = "",
                pushedGenerationByValue = history.pushedGenerationByValue,
            ),
            "the upstream's echo of an oversized push is not an external rewrite",
        )
    }

    /**
     * A value that fits the ledger is held as itself, and one that does not is held
     * under a fingerprint — the two live in separate spaces, so neither can be taken
     * for the other.
     */
    @Test
    fun aShortValueIsNotTakenForAnOversizedOne() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val oversized = "a".repeat(PUSH_LEDGER_MAX_KEY_LENGTH + 1)
        history.recordPush(oversized)
        history.recordPush("aaaa")

        assertEquals(
            2,
            history.pushedGenerationByValue.size,
            "the two values are two pushes",
        )
        assertTrue(oversized in history.pushedGenerationByValue, "the oversized push is held")
        assertTrue("aaaa" in history.pushedGenerationByValue, "the short push is held")
    }

    /**
     * The fingerprint is the value's length and the SHA-256 of its bytes, so two
     * values of the same length do not share a key unless their bytes hash alike.
     */
    @Test
    fun twoOversizedValuesOfTheSameLengthAreDifferentPushes() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val first = "a".repeat(PUSH_LEDGER_MAX_KEY_LENGTH + 1)
        val second = "b".repeat(PUSH_LEDGER_MAX_KEY_LENGTH + 1)
        history.recordPush(first)
        history.recordPush(second)

        assertEquals(
            2,
            history.pushedGenerationByValue.size,
            "the two values are two pushes",
        )
        assertTrue(first in history.pushedGenerationByValue, "the first push is held")
        assertTrue(second in history.pushedGenerationByValue, "the second push is held")
    }

    /**
     * The fingerprint must be wide enough that two pushes do not merge: a merged push
     * is read as an external rewrite, and that overwrites newer text.
     *
     * The key of an oversized value is the marker, the 256-bit digest and the value's
     * length — so the ledger's own accounting says how wide the fingerprint is.
     */
    @Test
    fun theFingerprintIsA256BitDigestSoTwoPushesDoNotMerge() {
        val history = BridgeHistory(initialText = "", initialRevision = null)
        val oversized = "h".repeat(PUSH_LEDGER_MAX_KEY_LENGTH + 1)
        history.recordPush(oversized)

        val expected = 1 + 64 + 1 + oversized.length.toString().length
        assertEquals(
            expected,
            history.pushedGenerationByValue.characters,
            "the fingerprint is a 256-bit digest, not a short hash",
        )
    }

    /**
     * A screen that writes the field's text on the way out pushes it there; a screen
     * that writes at a moment of its own choosing — the save — does not. The push on
     * the way out would hand the upstream the text of a draft the person threw away.
     */
    @Test
    fun onlyAScreenThatWritesOnTheWayOutPushesOnTheWayOut() {
        val ledger = PushLedger.of("ab" to 1L)

        assertTrue(
            shouldFlushOnDisposal(
                fieldText = "abc",
                externalText = "ab",
                isRewritePending = false,
                pushedGenerationByValue = ledger,
                flushOnDispose = true,
            ),
            "a screen that writes the draft on the way out sends the pending edit",
        )
        assertFalse(
            shouldFlushOnDisposal(
                fieldText = "abc",
                externalText = "ab",
                isRewritePending = false,
                pushedGenerationByValue = ledger,
                flushOnDispose = false,
            ),
            "a screen that writes on its own schedule does not push on the way out",
        )
    }

    @Test
    fun retypingPreviouslyPushedValueAfterExternalRewriteIsANewEdit() {
        val history = BridgeHistory(initialText = "A", initialRevision = 0L)
        var delivered = mutableListOf<String>()
        val deliver = { text: String ->
            if (history.lastPushedText != text) {
                history.recordPush(text)
                delivered += text
            }
        }
        deliver("A")
        // External rewrite to B starts a new epoch.
        history.lastPushedText = null
        history.lastExternalText = "B"
        // User re-types A and flushes immediately.
        deliver("A")
        assertEquals(
            listOf("A", "A"),
            delivered,
            "re-typing a previously pushed value after external rewrite must be delivered",
        )
    }
}
