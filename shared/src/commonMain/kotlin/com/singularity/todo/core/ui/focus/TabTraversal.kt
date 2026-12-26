package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import com.singularity.todo.core.ui.isDesktopPlatform

/**
 * Gives Tab and Shift+Tab to the focus traversal.
 *
 * Compose's own traversal is the default everywhere: it visits the focusable
 * controls in the order they are drawn, skips the disabled and the hidden ones, and
 * wraps around the ends of a form. A field that is **one** line of text but is
 * **drawn** as several — a task title that wraps over three lines — is the one
 * place the default is not enough: a multiline field swallows the Tab key and
 * writes a tab character into the text instead of moving the focus. For a title,
 * that character is noise in the task's name, and the key is the keyboard's way of
 * saying "the next field".
 *
 * The fix is local on purpose. A field that *is* an editor — the rich text editor,
 * a code block — keeps its own meaning for the key: there, Tab is text, and the
 * traversal is not what the person asked for. Nothing here intercepts Tab globally:
 * the modifier is applied by the component that owns the field, and a component
 * that means Tab as text simply does not apply it.
 *
 * Desktop only. Android has no Tab key on its keyboard, and the modifier must not
 * change what a hardware keyboard does on a phone.
 */
@Composable
fun Modifier.tabMovesFocus(): Modifier {
    if (!isDesktopPlatform) return this
    val focusManager = LocalFocusManager.current
    return onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown && event.key == Key.Tab) {
            focusManager.moveFocus(
                if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next,
            )
            true
        } else {
            false
        }
    }
}
