package com.singularity.todo.shared.fixture.android

/**
 * A focus call in an `androidMain` production source, under the name the `commonMain` fixture
 * uses.
 *
 * The two files are the collision: the same name, the same relative path, two source sets.
 * The gate has to keep both — see the `commonMain` fixture's note.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * shell fixture's note.
 */
@Suppress("unused")
class App {
    /** The screen asking for the focus, the way a screen may. */
    fun askForTheFocus(focusManager: FocusManager) {
        focusManager.requestFocus()
    }
}
