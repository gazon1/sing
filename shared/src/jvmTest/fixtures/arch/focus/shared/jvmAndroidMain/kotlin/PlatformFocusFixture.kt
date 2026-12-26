package com.singularity.todo.shared.fixture.jvmandroid

/**
 * A focus call in a `jvmAndroidMain` production source.
 *
 * The platform source sets are production code of the module, and a gate that reads only the
 * common code reports green about the code it never read.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * shell fixture's note.
 */
@Suppress("unused")
class PlatformFocusFixture {
    /** The screen asking for the focus, the way a screen may. */
    fun askForTheFocus(focusManager: FocusManager) {
        focusManager.requestFocus()
    }
}
