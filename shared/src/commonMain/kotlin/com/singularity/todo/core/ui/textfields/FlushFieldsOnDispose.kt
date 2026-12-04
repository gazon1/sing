package com.singularity.todo.core.ui.textfields

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Flushes the given fields when the composition that called this is torn down.
 *
 * The last keystroke has to reach the upstream on the way out.
 *
 * The bridge pushes a field's text upstream asynchronously — the push is observed, so it
 * lands a beat after the keystroke. A user who typed the first character of a name and
 * left the screen in the same frame would leave the upstream without it, and the
 * bridge's own disposal push declines: it only pushes when the upstream is *behind*,
 * and an upstream that never received a push is not behind — it simply never heard.
 *
 * The flush therefore has to be asked for by the component that owns the handle, in the
 * component's own disposal. The bridge unbinds a handle when the field leaves the
 * composition, and Compose disposes in the reverse order of registration: this effect
 * is registered *after* the fields it flushes, so it is disposed *before* them — the
 * handles are still bound here, and the flush reaches the upstream.
 *
 * A parent that asks for the same flush after its children are gone is asking a handle
 * that is already unbound, and the flush does nothing.
 *
 * @param flushes the handles to flush. Null handles are skipped — a screen that does not
 *   write what the field holds has no handle to ask. The call site must be *after* the
 *   fields the handles belong to, or the disposal order is the wrong one.
 */
@Composable
fun FlushFieldsOnDispose(vararg flushes: TextFieldFlush?) {
    DisposableEffect(*flushes) {
        onDispose {
            flushes.forEach { it?.flush() }
        }
    }
}
