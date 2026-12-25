package com.singularity.todo.android.fixture

/**
 * A focus call in the Android shell's production sources.
 *
 * The same obligation as the desktop shell's: the shell holds production sources of its own,
 * and a focus call there is a focus call like any other.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * fixture's note.
 */
@Suppress("unused")
class AndroidShellFocusFixture {
    /** The shell asking for the focus, the way a shell may. */
    fun askForTheFocus(focusManager: FocusManager) {
        focusManager.requestFocus()
    }
}
