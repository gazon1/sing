package com.singularity.todo.test.helpers

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused

/**
 * Waits for the node with [tag] to hold the focus, and fails with the timeout if
 * it never does.
 *
 * A field that asks for the focus when its screen appears and one that does not
 * look the same until somebody types: the difference is the `Focused` semantics,
 * and this is the assertion that reads it. A screen that stopped asking fails
 * here rather than silently costing the user a tap on the field.
 *
 * The wait is a poll, not a one-shot read: a focus request is applied by the
 * composition a frame after the node appears, so reading it straight after
 * [awaitTag] would race the very thing being asserted.
 */
@OptIn(ExperimentalTestApi::class)
fun DesktopComposeUiTest.assertTagFocused(tag: String) {
    awaitTag(tag)
    waitUntil(
        conditionDescription = "node with testTag '$tag' holds the focus",
        timeoutMillis = TIMEOUT_MS,
    ) {
        onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes().isNotEmpty()
    }
}

/**
 * Asserts that the node with [tag] does not hold the focus.
 *
 * The counterpart of [assertTagFocused] — and the half of the pair that is easy
 * to get wrong. A screen that asks for the focus asks for it from an effect: the
 * request travels through `LaunchedEffect` and lands a frame after the field
 * appears. "The field is not focused right now" is therefore a statement about
 * the frame, not about the screen, and a negative assertion that reads it before
 * the screen has finished its own work proves nothing at all — it is true of
 * every field on every screen, and it stays true until the frame lands.
 *
 * So the composition is settled first ([waitForIdle]) — everything the screen
 * started when the field appeared has been applied by then, the focus request
 * among it — and the focus is read after the settle. The read is then a fact
 * about the screen's finished state: a screen that takes the focus by itself
 * fails here, by name, instead of passing because it had not got round to
 * taking it yet.
 *
 * The failure is immediate rather than a timeout: the screen's answer is known
 * once the settle is over, and a violation that is reported only after the
 * timeout reads like a screen that *eventually* took the focus.
 */
@OptIn(ExperimentalTestApi::class)
fun DesktopComposeUiTest.assertTagNotFocused(tag: String) {
    awaitTag(tag)
    // The settle. The focus request the screen may have made is applied by the
    // composition, and this is the moment after which the absence of the focus
    // is the screen's answer rather than the frame's.
    waitForIdle()
    val focused = onAllNodes(hasTestTag(tag) and isFocused()).fetchSemanticsNodes()
    check(focused.isEmpty()) {
        "node with testTag '$tag' holds the focus, and this screen must not take it"
    }
}

/**
 * Asserts that the node with [tag] is not a field — that it carries no editable text.
 *
 * The counterpart of "is not focused": a detail screen that shows the title as text
 * and turns it into a field on a tap has two states, and the question "did the screen
 * open the editor by itself?" is answered by the *shape* of the node, not only by
 * where the focus sits. A node that holds no `EditableText` is text; a node that holds
 * it is a field, and a field is an editor the person can type into.
 */
@OptIn(ExperimentalTestApi::class)
fun DesktopComposeUiTest.assertTagNotEditable(tag: String) {
    awaitTag(tag)
    val editable =
        onAllNodes(hasTestTag(tag))
            .fetchSemanticsNodes()
            .any { node -> node.config.getOrNull(SemanticsProperties.EditableText) != null }
    check(!editable) { "node with testTag '$tag' is an editable field; it should be text" }
}
