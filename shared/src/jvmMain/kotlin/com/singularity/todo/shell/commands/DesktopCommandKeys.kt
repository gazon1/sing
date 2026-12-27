package com.singularity.todo.shell.commands

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import com.singularity.todo.core.commands.CommandShortcut

/**
 * The canonical token of a letter key.
 *
 * The token is the name the shortcut table and the palette speak in, so a
 * shortcut is written once and read the same by the keyboard adapter and by
 * the person reading the docs.
 */
private val LETTER_TOKENS: Map<Key, String> =
    mapOf(
        Key.A to "A",
        Key.B to "B",
        Key.C to "C",
        Key.D to "D",
        Key.E to "E",
        Key.F to "F",
        Key.G to "G",
        Key.H to "H",
        Key.I to "I",
        Key.J to "J",
        Key.K to "K",
        Key.L to "L",
        Key.M to "M",
        Key.N to "N",
        Key.O to "O",
        Key.P to "P",
        Key.Q to "Q",
        Key.R to "R",
        Key.S to "S",
        Key.T to "T",
        Key.U to "U",
        Key.V to "V",
        Key.W to "W",
        Key.X to "X",
        Key.Y to "Y",
        Key.Z to "Z",
    )

/**
 * The canonical token of a digit key.
 */
private val DIGIT_TOKENS: Map<Key, String> =
    mapOf(
        Key.Zero to "0",
        Key.One to "1",
        Key.Two to "2",
        Key.Three to "3",
        Key.Four to "4",
        Key.Five to "5",
        Key.Six to "6",
        Key.Seven to "7",
        Key.Eight to "8",
        Key.Nine to "9",
    )

/**
 * The canonical token of the keys that are not letters or digits.
 *
 * The spacebar is the one key whose platform name and canonical token differ:
 * the token is `Space`, because that is what the docs and the palette print.
 */
private val NAMED_TOKENS: Map<Key, String> =
    mapOf(
        Key.Enter to "Enter",
        Key.Escape to "Escape",
        Key.Spacebar to "Space",
        Key.Tab to "Tab",
        Key.Backspace to "Backspace",
        Key.Delete to "Delete",
        Key.Comma to "Comma",
        Key.Period to "Period",
        Key.Slash to "Slash",
        Key.F1 to "F1",
        Key.F2 to "F2",
        Key.F3 to "F3",
        Key.F4 to "F4",
        Key.F5 to "F5",
        Key.F6 to "F6",
        Key.F7 to "F7",
        Key.F8 to "F8",
        Key.F9 to "F9",
        Key.F10 to "F10",
        Key.F11 to "F11",
        Key.F12 to "F12",
    )

/**
 * The canonical token of a key, or null when the app binds nothing on it.
 */
fun Key.commandToken(): String? = LETTER_TOKENS[this] ?: DIGIT_TOKENS[this] ?: NAMED_TOKENS[this]

/**
 * The shortcut this key event is, or null when it is not a shortcut at all.
 *
 * A key without a modifier is not a shortcut: it is a character, and a
 * character belongs to whatever is being typed into.
 */
fun KeyEvent.commandShortcut(): CommandShortcut? =
    shortcutOf(
        key = key,
        type = type,
        ctrl = isCtrlPressed,
        shift = isShiftPressed,
        alt = isAltPressed,
        meta = isMetaPressed,
    )

/**
 * The shortcut these facts of a key make, or null when they make none.
 *
 * The mapping lives here and not in the event, so that the window and the
 * test harness read it the same way. A harness that spelled the mapping out
 * again was a second mapping: a green test said nothing about the window, and
 * the two drifted apart the way two copies always drift.
 *
 * - a key that is not down is not a key press, and not a shortcut;
 * - a key the app binds nothing on is not a shortcut;
 * - a key without a modifier is a character, and a character belongs to
 *   whatever is being typed into.
 */
fun shortcutOf(
    key: Key,
    type: KeyEventType,
    ctrl: Boolean = false,
    shift: Boolean = false,
    alt: Boolean = false,
    meta: Boolean = false,
): CommandShortcut? {
    if (type != KeyEventType.KeyDown) return null
    val token = key.commandToken() ?: return null
    if (listOf(ctrl, shift, alt, meta).none { it }) return null
    return CommandShortcut(key = token, ctrl = ctrl, shift = shift, alt = alt, meta = meta)
}
