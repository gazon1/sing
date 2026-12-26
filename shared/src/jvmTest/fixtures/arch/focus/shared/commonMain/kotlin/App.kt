package com.singularity.todo.shared.fixture.common

/**
 * A focus call in a `commonMain` production source.
 *
 * The file's NAME is the point: `App.kt` is in `commonMain`, in `androidMain` and in
 * `jvmMain`, and an inventory keyed by the path alone lets the second of them overwrite the
 * first. A call site that disappears from the inventory is a call site nobody wrote down.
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
