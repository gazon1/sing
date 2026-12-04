package com.singularity.todo.core.ui.textfields

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import com.singularity.todo.core.text.OwnedText
import com.singularity.todo.core.text.StaticText
import com.singularity.todo.core.text.TextSource

/**
 * Decides whether an upstream value must overwrite the text a field currently holds.
 *
 * The upstream may lag behind what the user has already typed. A value the upstream
 * hands back that the field itself produced is an echo and must be ignored; a value
 * that differs from anything the field produced comes from outside the field and must
 * be applied.
 *
 * The naive alternative — "overwrite whenever the upstream differs from the field" —
 * live-locks: while the upstream is still catching up, it holds the *previous* text,
 * so the comparison passes and the keystrokes the user just made are reverted. Guarding
 * on the values the field handed out is what keeps the field's text and the upstream's
 * copy in agreement without fighting the user.
 *
 * Push tracking is generation-based: each local push records a generation for that value,
 * and a value the field ever pushed is treated as echo/lag (unless the upstream declares a
 * rewrite). The ledger is not a content history — the upstream's echo of a push *acknowledges*
 * it, and [BridgeHistory.pruneAcknowledgedPushes] drops pushes the upstream has already echoed,
 * so a long typing session holds only pushes still in flight instead of every prefix the user
 * typed. The soft character budget prunes only what the upstream has already
 * acknowledged, so an in-flight push survives it: dropping an in-flight push would let
 * its late echo be misread as an external rewrite and overwrite newer text. The hard
 * character limit is the deliberate exception — over it the oldest pushes go, in-flight
 * ones included, because a ledger that grows without bound is a worse failure than a
 * misread echo.
 *
 * Trade-off for static sources: if upstream deliberately rewrites to a previously-pushed
 * value, content alone cannot distinguish it from lag; owned sources resolve this via
 * revision ([isDeliberateRewrite]).
 *
 * @param externalText the upstream value.
 * @param lastEmitted the last text the field held.
 * @param currentText the text the field currently holds.
 * @param pushedGenerationByValue the latest push generation for each text the field pushed.
 * @param isDeliberateRewrite `true` when the upstream declared this value a rewrite.
 * @return `true` when [externalText] must be written into the field.
 */
internal fun shouldPullExternalText(
    externalText: String,
    lastEmitted: String,
    currentText: String,
    pushedGenerationByValue: PushLedger = PushLedger(),
    isDeliberateRewrite: Boolean = false,
): Boolean =
    if (isDeliberateRewrite) {
        externalText != currentText
    } else {
        externalText != lastEmitted &&
            externalText != currentText &&
            externalText !in pushedGenerationByValue
    }

/**
 * Decides whether the field's text must be pushed upstream.
 *
 * A value the upstream already holds is an echo — the upstream's own copy coming back
 * around — and pushing it again would mark the field dirty for no reason. The field's
 * *initial* text is such an echo: it is seeded from the upstream, so pushing it would
 * write the upstream's own value back to it.
 *
 * @param fieldText the text the field currently holds.
 * @param externalText the upstream value.
 * @return `true` when [fieldText] must be pushed upstream.
 */
internal fun shouldPushFieldText(
    fieldText: String,
    externalText: String,
): Boolean = fieldText != externalText

/**
 * Decides whether the field's text must be pushed when the field leaves the composition.
 *
 * Three states, and only one of them is pushed:
 *
 * - The upstream already holds the text — nothing to push.
 * - The upstream is *behind*: its value is the last known upstream/pushed echo, so the
 *   field is ahead and the edit must be preserved.
 * - The upstream moved to a value the field never pushed and never held as an upstream
 *   echo — a replacement from outside (discarded draft, cleared query). Pushing would
 *   resurrect discarded text, so it must not happen.
 *
 * A field whose upstream received no push yet has an upstream value the field never
 * pushed. That case is ambiguous from content alone, so this guard stays conservative:
 * it does not push. Screens that must preserve the very first unsaved character before
 * a write/navigation use an explicit [TextFieldFlush] and call [shouldFlushOnDemand].
 *
 * @param fieldText the text the field currently holds.
 * @param externalText the upstream value.
 * @param pushedGenerationByValue the latest push generation for each text the field pushed.
 * @return `true` when the field's text must be pushed on the way out.
 */
internal fun shouldFlushOnDispose(
    fieldText: String,
    externalText: String,
    pushedGenerationByValue: PushLedger,
): Boolean = shouldPushFieldText(fieldText, externalText) && externalText in pushedGenerationByValue

/**
 * Decides whether the field's text must be pushed when the field leaves the composition.
 *
 * The content-only guard of [shouldFlushOnDispose] cannot see a pending owned rewrite:
 * the upstream holds a value the field pushed, so the guard alone would resend the text
 * the upstream just replaced. The rewrite check comes first — a field that is behind must
 * not push what it holds.
 *
 * @param fieldText the text the field currently holds.
 * @param externalText the upstream value.
 * @param isRewritePending `true` when the upstream replaced the value and the field has not taken it yet.
 * @param pushedGenerationByValue the latest push generation for each text the field pushed.
 * @param flushOnDispose whether the screen writes the field's text on the way out at all.
 *   A screen that writes at a moment of its own choosing — a save, a submit — does
 *   not: the push would hand the upstream the text of a draft the person threw away.
 * @return `true` when the field's text must be pushed on the way out.
 */
internal fun shouldFlushOnDisposal(
    fieldText: String,
    externalText: String,
    isRewritePending: Boolean,
    pushedGenerationByValue: PushLedger,
    flushOnDispose: Boolean = true,
): Boolean =
    flushOnDispose &&
        !isRewritePending &&
        shouldFlushOnDispose(fieldText, externalText, pushedGenerationByValue)

/**
 * Decides whether a static upstream replaced the value and the field has not taken it yet.
 *
 * A static source carries no count of the replacements, so the replacement is recognised
 * from the upstream's own movement: the value the bridge last saw it hold, and the
 * generation-based push map.
 *
 * - **The upstream still holds what it held** → the field is *ahead*: what it holds is the
 *   pending edit, and the flush must send it.
 * - **The upstream holds a value the field pushed** → that is the echo of a push, or an
 *   upstream that lags behind. Either way the field is not behind.
 * - **Anything else** → the upstream wrote the value itself — a cleared draft, a discarded
 *   query. The field has not taken it yet: it is *behind*, and pushing what it holds would
 *   undo the replacement.
 *
 * The one case this cannot tell is an upstream that replaced the value with a text the field
 * pushed earlier: from the field's side that is the same as a lagging upstream, and the
 * lagging case wins — the same trade-off the owned source solves with its count.
 *
 * @param externalText the upstream value.
 * @param lastExternalText the value the bridge last saw the upstream hold.
 * @param pushedGenerationByValue the latest push generation for each text the field pushed.
 * @return `true` when the upstream replaced the value and the field has not taken it yet.
 */
internal fun isStaticReplacementPending(
    externalText: String,
    lastExternalText: String,
    pushedGenerationByValue: PushLedger,
): Boolean = externalText != lastExternalText && externalText !in pushedGenerationByValue

/**
 * Decides whether a bridged field's text must be pushed upstream **now**.
 *
 * The bridge's own push is asynchronous: the text is observed, so it lands a beat
 * after the keystroke. A screen that writes what the field holds — a note editor
 * that saves on the way out — has to ask for the push to happen *now*, or it writes
 * the text from before the last keystroke.
 *
 * Two questions, and the second one is the careful one:
 *
 * - **Does the upstream already hold this text?** Then there is nothing to push.
 * - **Did the upstream replace the value?** Then the field is behind, and pushing
 *   what it holds would undo the replacement. The owner says so with the count of
 *   replacements, and the field reads it: a count that moved while the field still
 *   holds the old text means the replacement has not reached the field yet. A static
 *   upstream has no count, so its replacement is recognised from the upstream's own
 *   movement instead — see [isStaticReplacementPending].
 *
 * Everything else is a pending edit — the upstream is behind, the field holds
 * something the upstream does not — and it goes out now.
 *
 * @param fieldText the text the field currently holds.
 * @param externalText the upstream value.
 * @param isRewritePending `true` when the upstream replaced the value and the field
 *   has not taken it yet.
 * @return `true` when [fieldText] must be pushed upstream now.
 */
internal fun shouldFlushOnDemand(
    fieldText: String,
    externalText: String,
    isRewritePending: Boolean,
): Boolean = !isRewritePending && fieldText != externalText

/**
 * A handle to a bridged field's edit that has not reached the upstream yet.
 *
 * The bridge pushes a field's text upstream asynchronously — the push is observed,
 * so it lands a beat after the keystroke. A screen that writes what the field holds
 * has to ask for that push to happen *now*, or it writes the text from before the
 * last keystroke.
 *
 * The bridge fills the handle in; the caller only calls [flush]. A handle that was
 * never filled in — the field was never composed — flushes nothing.
 */
class TextFieldFlush {
    private var action: (() -> Unit)? = null

    /** Binds the bridge's push. A handle is owned by one field at a time. */
    internal fun bind(action: () -> Unit) {
        this.action = action
    }

    /** Unbinds this handle's action if it is still the one bound. */
    internal fun unbind(action: () -> Unit) {
        if (this.action === action) this.action = null
    }

    /** Pushes the field's current text upstream, if the upstream is behind. */
    fun flush() {
        action?.invoke()
    }
}

/**
 * How many characters the bridge's push ledger may hold before the oldest pushes are
 * forgotten.
 *
 * The ledger answers "did the field push this value", and the pushes it has to answer
 * for are the ones the upstream has not echoed back yet — a handful of keystrokes at
 * most. The budget is generous against that and still bounded: a description typed and
 * re-typed for an hour costs a few kilobytes, not the sum of every prefix the user
 * produced.
 */
internal const val PUSH_LEDGER_CHARACTER_BUDGET: Int = 8 * 1024

/**
 * The hard ceiling on the push ledger's characters.
 *
 * The budget above is a soft one: it prunes the pushes the upstream has already
 * acknowledged, and it cannot prune anything else without risking a late echo.
 * A stretch in which the upstream never acknowledges anything — it holds a value
 * the field never pushed, or it is simply slow — would therefore let the ledger
 * grow without bound, and a field held open for hours would keep every prefix
 * the user ever typed.
 *
 * This limit closes that contract: over it, the oldest entries go and the newest
 * stays. Forgetting an in-flight push means its late echo is read as an external
 * rewrite — the shortcut the ledger's budget already documents — but a ledger
 * that grows forever is a leak, and a leak in a field the user cannot close is
 * worse than the shortcut.
 *
 * The ceiling is real: every key the ledger holds is bounded (see
 * [PUSH_LEDGER_MAX_KEY_LENGTH]), so not even a single oversized value can put the
 * ledger over the limit — the value is held under a fingerprint of itself.
 */
internal const val PUSH_LEDGER_HARD_CHARACTER_LIMIT: Int = 64 * 1024

/**
 * What the bridge remembers between emissions.
 *
 * Plain fields, not snapshot state: nothing composes from these values, they are only
 * read by the bridge's own coroutines, and a snapshot write per keystroke is work the
 * frame does not need.
 */
internal class BridgeHistory(initialText: String, initialRevision: Long?) {
    /** The last text the field held, seed included. */
    var lastEmitted: String = initialText

    /**
     * The last value the upstream was observed to hold.
     *
     * A static upstream carries no count of the replacements, so the bridge watches the
     * upstream's own value: a value the upstream does not hold any more is one it wrote
     * itself — the echo of a push, or a replacement from the outside.
     */
    var lastExternalText: String = initialText

    /**
     * Latest local push generation by text value.
     *
     * The ledger's order is the order of the pushes, so the oldest entries are the
     * ones at the front: that is what lets [recordPush] keep the ledger under its
     * character budget without forgetting the pushes that are still in flight.
     */
    val pushedGenerationByValue: PushLedger = PushLedger()

    /**
     * The text of the last push the field handed to the upstream, or `null` when it
     * has pushed nothing yet.
     *
     * One value is delivered once. The disposal push and the on-demand flush both
     * deliver the same field text, and an owner that flushes on the way out runs
     * before the bridge's own disposal — without this, the value would go out twice
     * and the upstream would see the same keystroke as two edits.
     */
    var lastPushedText: String? = null

    /** Monotonic local push generation; used to order push/echo observations. */
    var nextPushGeneration: Long = 0L

    /** Generation of the latest upstream observation for values this field pushed. */
    var lastObservedPushedGeneration: Long = -1L

    /**
     * The text of a replacement the field has not taken yet.
     *
     * The upstream declared a replacement and the bridge has consumed the
     * declaration, but the field still shows the old text. Until the field takes
     * the new text, the field is *behind* — and what it holds is not what the
     * upstream wants.
     */
    var pendingRewriteText: String? = null

    /**
     * The last revision token the bridge saw.
     *
     * A revision that differs from this one is the upstream declaring a rewrite; the
     * token is remembered so the same declaration arriving twice is not read as two
     * rewrites. It starts at the token the field was created with, so the *first*
     * upstream value is never mistaken for a rewrite.
     *
     * `null` means the upstream never declared a rewrite — a [StaticText]. There
     * is no token to compare, and the guard stays exactly as it was.
     */
    var lastRevision: Long? = initialRevision

    /** Records a text the field pushed upstream. */
    fun recordPush(text: String): Long {
        val generation = nextPushGeneration++
        // The ledger's order is the generation order: a value that is pushed again
        // becomes the newest entry, not the one it was first pushed as.
        pushedGenerationByValue.record(text, generation)
        lastPushedText = text
        pruneAcknowledgedPushes()
        trimLedger()
        return generation
    }

    /**
     * Keeps the push ledger under its character budget by dropping acknowledged pushes.
     *
     * The ledger is not a content history: a long typing session holds every prefix as a
     * key, which is the sum of prefix lengths. Acknowledged pushes (upstream has echoed a
     * generation at or after them) are safe to forget. Unacknowledged pushes are not:
     * evicting an in-flight push lets its late echo be misread as an external rewrite and
     * overwrite newer text. So the budget only prunes acknowledged entries; in-flight
     * entries are kept even when they exceed the budget.
     *
     * The hard limit is what closes the size contract for a stretch in which nothing
     * is ever acknowledged: over it, the oldest entries go — the ones the user typed
     * first — and the newest stays, because a lagging upstream may still echo it back.
     */
    private fun trimLedger() {
        if (pushedGenerationByValue.characters <= PUSH_LEDGER_CHARACTER_BUDGET) return
        pruneAcknowledgedPushes()
        if (pushedGenerationByValue.characters <= PUSH_LEDGER_HARD_CHARACTER_LIMIT) return
        evictOldestPushes()
    }

    /**
     * Forgets the oldest pushes until the ledger is under its hard limit.
     *
     * Insertion order is generation order, so the oldest entry is the first one. The
     * newest is never evicted: it is the push a lagging upstream is most likely to echo
     * back, and the whole point of the ledger is to recognise that echo.
     */
    private fun evictOldestPushes() {
        pushedGenerationByValue.evictOldest(PUSH_LEDGER_HARD_CHARACTER_LIMIT)
    }

    /**
     * Drops pushes the upstream has already acknowledged.
     *
     * An upstream echo at generation G confirms every push with generation <= G. Those
     * entries can no longer be needed to distinguish a late echo from an external rewrite:
     * the upstream has already moved past them.
     */
    private fun pruneAcknowledgedPushes() {
        val ackedThrough = lastObservedPushedGeneration
        if (ackedThrough < 0L) return
        pushedGenerationByValue.removeAcknowledged(ackedThrough)
    }

    /** Records that upstream was observed at [text]. */
    fun recordObservedExternal(text: String) {
        val generation = pushedGenerationByValue.generationOf(text) ?: return
        if (generation <= lastObservedPushedGeneration) return
        lastObservedPushedGeneration = generation
        pruneAcknowledgedPushes()
    }

    /**
     * Decides whether the upstream replaced the value and the field has not taken it.
     *
     * Two moments count as *the field is behind*:
     *
     * - The upstream declared a replacement the bridge has not consumed yet — the
     *   count moved, so the value that came with it is a rewrite.
     * - The bridge consumed the declaration and is writing the new text into the
     *   field, but the field still shows the old one.
     *
     * In both moments the field is behind, and pushing what it holds would undo the
     * replacement. In every other moment the field is ahead: the upstream is the one
     * that is behind, and what the field holds is the pending edit.
     *
     * A static upstream has no count to declare anything with, so its replacement is
     * recognised from the upstream's own movement — see [isStaticReplacementPending].
     *
     * @param fieldText the text the field currently holds.
     * @param externalText the upstream value.
     * @param revision the owner's count of the replacements, or `null` when the
     *   upstream never declares a rewrite.
     * @return `true` when the upstream replaced the value and the field is behind.
     */
    fun isRewritePending(
        fieldText: String,
        externalText: String,
        revision: Long?,
    ): Boolean {
        val pending = pendingRewriteText
        if (pending != null) {
            if (pending == fieldText || pending != externalText) {
                // The field took the replacement, or the upstream moved on: the
                // replacement is not waiting any more. A new epoch starts: the
                // user may type a value that was pushed before the rewrite, and
                // that is a new edit, not a duplicate delivery.
                pendingRewriteText = null
                lastPushedText = null
            } else {
                return true
            }
        }
        if (revision != null) return revision != lastRevision
        return isStaticReplacementPending(externalText, lastExternalText, pushedGenerationByValue)
    }
}

/**
 * Pushes the field's text upstream, now.
 *
 * The bridge's own push is asynchronous — the text is observed, so it lands a beat
 * after the keystroke. A screen that writes what the field holds asks for the push
 * to happen *now*, or it writes the text from before the last keystroke.
 *
 * @param state the field's state.
 * @param history what the bridge remembers between emissions.
 * @param externalText the upstream value.
 * @param onTextChanged invoked with the field text.
 * @param revision the owner's count of the replacements, or `null` when the upstream
 *   never declares a rewrite.
 */
private fun pushFieldTextNow(
    state: TextFieldState,
    history: BridgeHistory,
    externalText: String,
    onTextChanged: (String) -> Unit,
    revision: Long?,
) {
    val text = state.text.toString()
    val rewritePending = history.isRewritePending(text, externalText, revision)
    if (rewritePending) return

    if (text == externalText) {
        val pushedGeneration = history.pushedGenerationByValue.generationOf(text)
        val hasPendingLocalPush =
            pushedGeneration != null && pushedGeneration > history.lastObservedPushedGeneration
        if (!hasPendingLocalPush) return
        history.lastEmitted = text
        history.lastObservedPushedGeneration =
            maxOf(history.lastObservedPushedGeneration, pushedGeneration)
        // The upstream already holds the value. The delivery is the edit, and a delivery
        // that already happened (the owner flushed on the way out before the bridge's own
        // disposal) must not go out again.
        deliverOnce(text, history, onTextChanged)
        return
    }

    history.lastEmitted = text
    deliverOnce(text, history, onTextChanged)
}

/**
 * Delivers [text] to the upstream, exactly once per edit epoch.
 *
 * The bridge has three ways to deliver the same field text — the observed push, the
 * on-demand flush, and the disposal flush — and an owner that flushes on the way out
 * runs its disposal *before* the bridge's own, so two of them routinely see the same
 * text. The gate is the last text handed out in the current epoch, not across the
 * field's whole lifetime: an external rewrite starts a new epoch, so re-typing a
 * previously pushed value is a new edit that must be delivered.
 */
private fun deliverOnce(
    text: String,
    history: BridgeHistory,
    onTextChanged: (String) -> Unit,
) {
    if (history.lastPushedText == text) return
    history.recordPush(text)
    onTextChanged(text)
}

/**
 * Owns the text of a state-based text field and keeps a ViewModel-owned string in sync.
 *
 * The field is the source of truth while the user types: edits are pushed to [onTextChanged]
 * (typically `viewModel.onIntent(...)`). Values that arrive from outside the field — a re-seeded
 * draft, a title rewritten by the AI, a query cleared by the ViewModel — are pulled back into the
 * field.
 *
 * The pull is guarded by the values this helper pushed, so a slow or debounced upstream can
 * never overwrite what the user is currently typing, and a lagging upstream that echoes an
 * older push cannot undo the user's latest edit either. The push is guarded the other way
 * round: a value the upstream already holds is an echo and is not written back.
 *
 * The last edit is flushed when the field leaves the composition. The push is asynchronous —
 * a `snapshotFlow` emission lands on the next frame — so a user who types and navigates away
 * in the same frame would otherwise leave the upstream one character behind.
 *
 * The state lives in the composable, not in the ViewModel: a `TextFieldState` is a plain holder,
 * but the ViewModel's contract in this project is a single immutable UI state, and a mutable
 * buffer inside it would be a second source of truth for the same value.
 *
 * ## The source says who may rewrite the field
 *
 * The upstream may replace the value in two ways, and the difference is behavioural: an
 * upstream that only loads or clears the value cannot produce a value the field has produced,
 * while an upstream that *owns* the value can. The second case needs the owner to say so — a
 * rewrite that lands on a value the field pushed earlier is indistinguishable from a lagging
 * upstream — and the way it says so is the revision counter the owner keeps.
 *
 * That is why the source is a **type** and not a parameter with a default. The two shapes are
 * two overloads, so a field that holds an [OwnedText] cannot be wired as if its value
 * were static, and a field that passes a source through cannot freeze the counter: the
 * counter is not a parameter it can write down. Writing one down means *building* the
 * source, and building the source at the field is what the contract forbids.
 *
 * There is no third overload that takes a [TextSource] and decides at runtime. A component
 * that serves two upstreams — the task editor serves the create draft and the detail
 * draft — cannot say which kind of upstream it holds, so it is split: each half knows its
 * kind, and the kind is a compile-time property of the parameter it is given.
 *
 * This is the overload for a screen that does not write the field's text at a
 * moment of its own choosing: it has no handle to ask for a push, so the bridge
 * pushes the text as it is observed — and on the way out, which is the only chance
 * such a screen has. A screen that writes — a save, a send, a close that writes —
 * uses the overload that takes the handle.
 *
 * @param source the upstream's value and the authority over it. Built by the owner.
 * @param onTextChanged invoked with the field text whenever the user edits it.
 * @return the [TextFieldState] to hand to the text field.
 * @see TextSource for the two shapes and why the question is a type.
 */
@Composable
fun rememberBridgedTextFieldState(
    source: OwnedText,
    onTextChanged: (String) -> Unit,
): TextFieldState = rememberBridgedTextFieldState(source.text, onTextChanged, source.revision)

/**
 * Owns the text of a state-based text field and keeps a ViewModel-owned string in sync.
 *
 * This is the overload for a screen that *writes* what the field holds: the note
 * editor saves on the way out, and the bridge's own push is asynchronous — the text
 * is observed, so it lands a beat after the keystroke. A screen that writes the draft
 * in the same frame as the last keystroke would otherwise write the text from before
 * that keystroke (#2724).
 *
 * The handle is the ask: the screen calls [TextFieldFlush.flush] before it writes, and
 * the bridge pushes what the field holds — unless the upstream replaced the value and
 * the field has not taken it yet, in which case the field is behind and pushing would
 * undo the replacement.
 *
 * @param source the upstream's value and the authority over it. Built by the owner.
 * @param onTextChanged invoked with the field text whenever the user edits it.
 * @param flush the handle the screen asks for the push through.
 * @return the [TextFieldState] to hand to the text field.
 * @see TextSource for the two shapes and why the question is a type.
 */
@Composable
fun rememberBridgedTextFieldState(
    source: OwnedText,
    onTextChanged: (String) -> Unit,
    flush: TextFieldFlush,
): TextFieldState = rememberBridgedTextFieldState(source.text, onTextChanged, source.revision, flush)

/**
 * Owns the text of a state-based text field and keeps a ViewModel-owned string in sync.
 *
 * The upstream replaces the value only with values the field never produced — it loads the
 * value once, or clears it — so the echo guard needs no lifting and there is no counter to
 * read.
 *
 * A write from the outside is still a write: an upstream that clears its value leaves the
 * field behind, and a flush in that window must not push the field's old text back — that
 * would resurrect what was cleared. The bridge recognises the write from the upstream's own
 * value, since there is no count to read.
 *
 * @param source the upstream's value. Built by the owner.
 * @param onTextChanged invoked with the field text whenever the user edits it.
 * @param flush the handle the screen asks for an on-demand push through, or `null` when the
 *   screen does not write what the field holds. A screen that does — a save, a send, a close
 *   that writes — passes its handle here and flushes before the write; the bridge pushes
 *   what the field holds, unless the upstream replaced the value and the field has not
 *   taken it yet.
 * @param flushOnDispose whether the field pushes its text when it leaves the composition.
 *   A screen that writes on the way out wants it; a screen that writes at a moment of its
 *   own choosing — a save, a submit — does not: a push on the way out would deliver the
 *   text of a draft the person threw away. The create editor is that screen: it saves
 *   or discards, and never writes on the way out.
 * @return the [TextFieldState] to hand to the text field.
 * @see TextSource for the two shapes and why the question is a type.
 */
@Composable
fun rememberBridgedTextFieldState(
    source: StaticText,
    onTextChanged: (String) -> Unit,
    flush: TextFieldFlush? = null,
    flushOnDispose: Boolean = true,
): TextFieldState = rememberBridgedTextFieldState(source.text, onTextChanged, null, flush, flushOnDispose)

/**
 * The bridge itself.
 *
 * @param externalText the upstream value.
 * @param onTextChanged invoked with the field text whenever the user edits it.
 * @param revision the owner's count of the replacements, or `null` when the upstream never
 *   declares a rewrite.
 * @param flush the handle the screen asks for an on-demand push through, or `null` when
 *   the screen does not write what the field holds.
 * @param flushOnDispose whether the field pushes its text when it leaves the composition.
 */
@Composable
private fun rememberBridgedTextFieldState(
    externalText: String,
    onTextChanged: (String) -> Unit,
    revision: Long?,
    flush: TextFieldFlush? = null,
    flushOnDispose: Boolean = true,
): TextFieldState {
    // Seeded from the upstream: a field that starts empty while the upstream holds a loaded value
    // would push that empty value back on its first emission and wipe what was loaded.
    val state = rememberTextFieldState(initialText = externalText)
    val currentExternal by rememberUpdatedState(externalText)
    val currentOnTextChanged by rememberUpdatedState(onTextChanged)
    val currentRevision by rememberUpdatedState(revision)

    val history = remember { BridgeHistory(externalText, revision) }

    // field -> upstream
    LaunchedEffect(state) {
        fieldTextFlow(state)
            .collect { text ->
                // Every text the field holds is recorded, including the seed it started
                // with: the pull guard below compares the upstream against the last text
                // the field held, and the seed is one of them.
                history.lastEmitted = text
                if (!shouldPushFieldText(text, currentExternal)) return@collect
                val generation = history.recordPush(text)
                currentOnTextChanged(text)
                history.lastPushedText = text
                // If upstream is already at this value, record the observation so a
                // later on-demand flush can still detect a newer pending local edit.
                if (currentExternal == text) {
                    history.lastObservedPushedGeneration =
                        maxOf(history.lastObservedPushedGeneration, generation)
                }
            }
    }

    // upstream -> field (only when the change did not come from us)
    LaunchedEffect(externalText, revision) {
        // A new revision is the upstream declaring a rewrite. The token is consumed here,
        // so the same declaration arriving twice is not read as two rewrites.
        val isRewrite = revision != null && revision != history.lastRevision
        if (isRewrite) {
            history.lastRevision = revision
            // Until the field takes the replacement, the field is behind: what it holds
            // is not what the upstream wants, and an on-demand push must not undo it.
            history.pendingRewriteText = externalText
        }
        val shouldPull =
            shouldPullExternalText(
                externalText = externalText,
                lastEmitted = history.lastEmitted,
                currentText = state.text.toString(),
                pushedGenerationByValue = history.pushedGenerationByValue,
                isDeliberateRewrite = isRewrite,
            )
        if (shouldPull) {
            state.setTextAndPlaceCursorAtEnd(externalText)
        }
        if (isRewrite || shouldPull) {
            // A new epoch: an external rewrite means re-typing a previously pushed
            // value is a new edit, not a duplicate of the old delivery.
            history.lastPushedText = null
        }
        history.recordObservedExternal(externalText)
        if (isRewrite) {
            history.pendingRewriteText = null
        }
        // The upstream's value has been seen: a static upstream has no count to declare a
        // replacement with, so this is where the bridge learns that the upstream wrote the
        // value itself.
        history.lastExternalText = externalText
    }

    // The on-demand push. The screen that writes what the field holds asks for it
    // through the handle, and the bridge pushes what the field holds — unless the
    // upstream replaced the value and the field has not taken it yet.
    val pushNow =
        remember(state, history) {
            {
                pushFieldTextNow(
                    state = state,
                    history = history,
                    externalText = currentExternal,
                    onTextChanged = currentOnTextChanged,
                    revision = currentRevision,
                )
            }
        }

    // The handle is bound to this field's push while this field owns it. The binding
    // is keyed by the pair: a handle that changes is unbound from the old field before
    // it is bound to the new one, and the disposal unbinds the exact handle that was
    // bound. Binding in SideEffect would leave a replaced handle bound to a field that
    // is still composed, and unbinding only by the current parameter would miss the
    // handle that was replaced.
    //
    // The dispose push below is in the same effect so the handle stays bound until
    // after that push: an owner that flushes on the way out does it from its own
    // disposal, and Compose disposes children before parents — the field's effect
    // runs after the owner's, so the handle must still be bound when the owner asks.
    // A separate DisposableEffect(state) would have the same key lifetime, but keeping
    // bind/push/unbind in one effect makes the ordering explicit.
    DisposableEffect(state, flush, flushOnDispose) {
        flush?.bind(pushNow)
        onDispose {
            val text = state.text.toString()
            history.lastEmitted = text
            // The push on the way out belongs to a screen that writes on the way out.
            // A screen that writes at a moment of its own choosing — the create editor,
            // which saves or discards — does not want it: the delivery would hand the
            // upstream the text of a draft the person threw away.
            val rewritePending = history.isRewritePending(text, currentExternal, currentRevision)
            if (
                shouldFlushOnDisposal(
                    text,
                    currentExternal,
                    rewritePending,
                    history.pushedGenerationByValue,
                    flushOnDispose,
                )
            ) {
                deliverOnce(text, history, currentOnTextChanged)
            }
            flush?.unbind(pushNow)
        }
    }

    return state
}
