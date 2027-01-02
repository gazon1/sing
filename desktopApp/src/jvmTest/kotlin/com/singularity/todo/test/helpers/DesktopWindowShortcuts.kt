package com.singularity.todo.test.helpers

import com.singularity.todo.shell.DesktopShortcutDispatch

/**
 * The shortcut seam of the window the harness mounted.
 *
 * A real Desktop window reads every key before the Compose tree does: the
 * window's preview handler is asked first, and a key it claims never reaches
 * the tree. The harness is the window here — there is no window in a test —
 * so the harness owns the seam, and [pressShortcut] asks it before the tree.
 *
 * The seam is held here rather than passed to every helper because the helper
 * that presses a key is called from the test body, and the test body does not
 * carry the window's plumbing. The desktop tests run one after another in one
 * JVM, so one mounted window at a time is the truth of the suite.
 */
object DesktopWindowShortcuts {
    /** The seam of the mounted window, or null when no app is mounted. */
    var dispatch: DesktopShortcutDispatch? = null
}
