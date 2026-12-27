package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Whether a transient overlay is borrowing the focus from the screen under it.
 *
 * The command palette is an overlay: it takes the focus while it is open and
 * gives it back when it closes. A field that loses the focus because an
 * overlay took it is not a field the person left — the person is still in it,
 * one layer down — so the field stays what it was instead of turning back
 * into text under the overlay.
 *
 * The holder is the shell's: the shell knows when the overlay is up, and the
 * screens under it ask. It is read *at the moment the focus is lost*, not
 * when the screen was drawn, so a screen never has to be recomposed to hear
 * that the overlay came or went.
 *
 * null where there is no overlay — on Android, in a preview, in a screen
 * mounted on its own — and a screen that sees null behaves exactly as it did
 * before.
 */
class FocusOverlayHolder {
    /** Whether an overlay is borrowing the focus right now. */
    var active: Boolean by mutableStateOf(false)
        internal set
}

/**
 * The holder a shell provides to the screens it draws.
 *
 * null everywhere else: without a shell there is no overlay to borrow the
 * focus.
 */
val LocalFocusOverlayHolder = compositionLocalOf<FocusOverlayHolder?> { null }
