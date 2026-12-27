@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.test.helpers

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import com.singularity.todo.shell.commands.shortcutOf

/**
 * Presses Tab, the way a keyboard does.
 *
 * The key is delivered to whatever holds the focus; when nothing does, it goes to
 * the root, which is how a person reaches the window in the first place. Either
 * way the key is a real key event on a real node — a test that only asserted
 * "a key was dispatched" would prove nothing about where the focus went.
 *
 * The caller reads the focus afterwards with [focusedTag], from the node's
 * `Focused` semantics — the same thing the platform reacts to, so a test that
 * passed while the focus sat elsewhere would be testing nothing.
 */
fun DesktopComposeUiTest.pressTab() {
    keyTarget().performKeyInput { pressKey(Key.Tab) }
    waitForIdle()
}

/**
 * Presses Shift+Tab — the way a keyboard goes *backwards*.
 *
 * Shift is held for the duration of the Tab press, which is what the platform
 * reports: a Tab key event carries the state of the modifier keys, and a bare
 * Shift press of its own is not a thing a keyboard sends.
 */
fun DesktopComposeUiTest.pressShiftTab() {
    keyTarget().performKeyInput {
        withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) }
    }
    waitForIdle()
}

/**
 * Presses a shortcut: the key with its modifiers held down.
 *
 * A shortcut is a key *and* the modifiers that were down when it was pressed —
 * a key event carries the state of the modifier keys, so a test that pressed
 * `P` with `Control` and `Shift` down is the only way to say "Ctrl+Shift+P"
 * the way a keyboard says it.
 *
 * The event goes to the window first, and to the node that holds the focus
 * when the window does not claim it — the same rule a real window follows:
 * the window's preview handler is asked before the Compose tree, and a key it
 * claims never reaches the tree. The window is what makes an app-wide
 * shortcut work at all: Compose gives a key event to the focus chain, and a
 * click on a list row moves the pointer and not the focus.
 */
fun DesktopComposeUiTest.pressShortcut(
    key: Key,
    ctrl: Boolean = false,
    shift: Boolean = false,
    alt: Boolean = false,
) {
    if (!claimedByWindow(key, ctrl, shift, alt)) {
        keyTarget().performKeyInput {
            when {
                ctrl && shift -> {
                    withKeyDown(Key.CtrlLeft) {
                        withKeyDown(Key.ShiftLeft) { pressKey(key) }
                    }
                }

                ctrl -> {
                    withKeyDown(Key.CtrlLeft) { pressKey(key) }
                }

                shift -> {
                    withKeyDown(Key.ShiftLeft) { pressKey(key) }
                }

                alt -> {
                    withKeyDown(Key.AltLeft) { pressKey(key) }
                }

                else -> {
                    pressKey(key)
                }
            }
        }
    }
    waitForIdle()
}

/**
 * Asks the window whether it claims this key.
 *
 * A key without a modifier is not a shortcut: it is a character, or it is
 * the palette's own Escape, and the window never claims those — they belong
 * to whatever is under them.
 */
private fun claimedByWindow(
    key: Key,
    ctrl: Boolean,
    shift: Boolean,
    alt: Boolean,
): Boolean {
    val dispatch = DesktopWindowShortcuts.dispatch ?: return false
    // The same mapping the window reads a key event through: a harness that
    // spelled the mapping out again was a second mapping, and a green test
    // said nothing about the window.
    val shortcut =
        shortcutOf(
            key = key,
            type = KeyEventType.KeyDown,
            ctrl = ctrl,
            shift = shift,
            alt = alt,
        ) ?: return false
    return dispatch.handle(shortcut)
}

/**
 * The tag of the node that holds the focus, or `null` when nothing does.
 *
 * The tag is the node's own `testTag`; a node that carries none is reported by
 * its content description, and failing that by its text — so a trail through the
 * shell's own controls is readable rather than a column of empty strings.
 */
fun DesktopComposeUiTest.focusedTag(): String? {
    val node =
        onAllNodes(isFocused())
            .fetchSemanticsNodes()
            .firstOrNull()
            ?: return null
    val tag = node.config.getOrNull(SemanticsProperties.TestTag)
    if (!tag.isNullOrBlank()) return tag
    val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
    if (!description.isNullOrBlank()) return description
    val text =
        node.config
            .getOrNull(SemanticsProperties.Text)
            ?.joinToString(" ") { it.text }
    return text?.takeIf { it.isNotBlank() }
}

/**
 * The node a key event is delivered to: the focused one, or the root.
 */
private fun DesktopComposeUiTest.keyTarget() =
    if (onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty()) {
        onAllNodes(isFocused())[0]
    } else {
        onAllNodes(isRoot())[0]
    }

/**
 * The trail the focus leaves behind over [steps] presses of Tab.
 *
 * The first entry is where the focus already was, so the trail reads as the
 * journey rather than as the list of places it arrived at. The walk is bounded:
 * a form that traps the focus would otherwise keep the loop going forever, and a
 * test that never finished would hang rather than fail.
 *
 * A step where nothing holds the focus is kept as a `null` — the walk really
 * did leave the focus nowhere, and a trail that dropped those entries would
 * report a journey that never happened. The caller reads the whole trail and
 * decides what a gap means for the screen under test.
 */
fun DesktopComposeUiTest.focusTrailAfterTabs(steps: Int): List<String?> {
    val trail = mutableListOf<String?>()
    repeat(steps) {
        trail += focusedTag()
        pressTab()
    }
    trail += focusedTag()
    return trail
}
