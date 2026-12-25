package com.singularity.todo.desktop.fixture.test

/**
 * A focus call in a *test* source set.
 *
 * The desktop tests ask for the focus on purpose — to prove that a screen does not take it —
 * so a test's focus call is not a call site of the product's focus policy. The gate has to leave
 * the test source sets out, or it would read a test's own setup as an autofocus.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * shell fixture's note.
 */
@Suppress("unused")
class DesktopTestFocusFixture {
    /** The test asking for the focus, the way a test may. */
    fun askForTheFocus(focusManager: FocusManager) {
        focusManager.requestFocus()
    }
}
