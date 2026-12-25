package com.singularity.todo.desktop.fixture

/**
 * A focus call in a desktop shell's production sources.
 *
 * The shell holds production sources of its own, and a focus call there is a focus call like
 * any other. The gate has to read the shells' production roots, or it reports green about the
 * code it never read.
 *
 * The file exists so the gate has something to catch. It sits under `src/jvmTest/fixtures/`,
 * which is not a Kotlin source path, so the compiler, detekt and the coverage gates never see
 * it: a tree that exists to be broken must stay out of the build.
 */
@Suppress("unused")
class DesktopShellFocusFixture {
    /** The shell asking for the focus, the way a shell may. */
    fun askForTheFocus(focusManager: FocusManager) {
        focusManager.requestFocus()
    }
}
