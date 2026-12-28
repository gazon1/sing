package com.singularity.todo.shell.commands

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType

/**
 * The key event of a key press.
 *
 * The event is built the way the platform builds it: the key, the kind of the
 * event, the character the key produces and the modifiers that were held
 * down. The keyboard of the desktop shell is asked about the event, and the
 * event is what the platform would have given it.
 */
@OptIn(InternalComposeUiApi::class)
internal fun desktopKeyEvent(
    key: Key,
    type: KeyEventType,
    ctrl: Boolean = false,
    shift: Boolean = false,
): KeyEvent =
    KeyEvent(
        key = key,
        type = type,
        codePoint = codePointOf(key),
        isCtrlPressed = ctrl,
        isShiftPressed = shift,
        isAltPressed = false,
    )

/**
 * The character the platform reports for a key.
 *
 * The letters are the ASCII range of the upper case: the platform reports
 * the character of the layout, and the control modifier is reported beside
 * it.
 */
internal fun codePointOf(key: Key): Int {
    val platformCode = (key.keyCode and 0xFFFFFFFFL).toInt()
    return when {
        platformCode in 'A'.code..'Z'.code -> platformCode
        platformCode in 'a'.code..'z'.code -> platformCode - ('a'.code - 'A'.code)
        platformCode in '0'.code..'9'.code -> platformCode
        else -> 0
    }
}
