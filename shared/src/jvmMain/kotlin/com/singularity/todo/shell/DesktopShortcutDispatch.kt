package com.singularity.todo.shell

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.input.key.KeyEvent

/**
 * How the window asks the shell to run a shortcut.
 *
 * Compose gives a key event to the *focus chain*: to the node that holds the
 * focus and to its ancestors, from the root down. When nothing holds the
 * focus there is no chain, and no `onPreviewKeyEvent` in the tree is ever
 * asked. That is not an edge case on the Desktop — it is what a window looks
 * like between a click on a list row and a Tab: the click moved the pointer,
 * not the focus, and "complete *this* task" is asked by exactly that person.
 *
 * So the shortcut is read at the window, which sees every key, and the window
 * hands it to the shell. The seam holds a handler and nothing else: no state,
 * no screen, no task. The handler belongs to the shell, and the shell asks
 * its own dispatcher — so a shortcut and a palette row run the same command
 * through the same path.
 *
 * The event is handed over as it is: the keymap runtime of the library turns
 * it into a stroke, and the app does not spell the mapping out a second time.
 *
 * The default is a no-op: a window that has no shell behind it has nothing to
 * run, and a shell that has no window behind it has no key to be given.
 */
class DesktopShortcutDispatch {
    private var handler: (KeyEvent) -> Boolean = { false }

    /**
     * Puts the handler that answers the window's shortcuts.
     *
     * The shell installs its handler on every recomposition, because the
     * handler reads the state of the moment: whether the palette is open,
     * whether a text field owns the keyboard. A handler installed once would
     * answer with the state it was built with.
     */
    fun install(handler: (KeyEvent) -> Boolean) {
        this.handler = handler
    }

    /**
     * Offers a key press to the shell.
     *
     * @return whether the shortcut ran a command. A shortcut the shell does
     *   not offer, or one it stands down for, runs nothing and says so — and
     *   the key then belongs to whatever is under it.
     */
    fun handle(event: KeyEvent): Boolean = handler(event)
}

/**
 * The seam a window provides to the shell it draws.
 *
 * `null` where there is no window: a preview, a component test, a shell
 * mounted on its own. The shell without a seam has no app-wide shortcut,
 * which is the same answer the window gives when nothing is focused.
 */
val LocalDesktopShortcutDispatch = staticCompositionLocalOf<DesktopShortcutDispatch?> { null }
