package com.singularity.todo.core.ui.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged

/**
 * Who owns the keyboard right now.
 *
 * A text field owns the keys while the caret is in it: the letters it gets
 * are text, and the shortcuts it has (bold, undo, paste) are the editor's. An
 * app-wide shortcut that took the key away from a field that is being typed
 * into would be a shortcut that eats a character.
 *
 * So the surfaces that take text say so here, and the desktop keyboard
 * adapter asks before it acts. The holder knows who owns the keyboard, not
 * what the keyboard is going to do with the key: it is a question about the
 * focus, and the editor answers it.
 *
 * Android has no holder — there is no keyboard adapter to ask — so the local
 * is null there and the modifier does nothing.
 */
class KeyboardOwnerHolder {
    private val owners = mutableStateListOf<Any>()

    /** Whether a text surface owns the keyboard right now. */
    val hasOwner: Boolean
        get() = owners.isNotEmpty()

    /** A surface says it owns the keyboard, or that it does not. */
    fun publish(
        publisher: Any,
        owns: Boolean,
    ) {
        if (owns) {
            if (publisher !in owners) owners.add(publisher)
        } else {
            owners.remove(publisher)
        }
    }

    /** A surface that left the composition gives the keyboard back. */
    fun release(publisher: Any) {
        owners.remove(publisher)
    }
}

/**
 * The holder a shell provides to the screens it draws.
 *
 * null everywhere else: without a shell that reads the keyboard, nobody has
 * to know who owns it.
 */
val LocalKeyboardOwnerHolder = compositionLocalOf<KeyboardOwnerHolder?> { null }

/**
 * Says that this surface owns the keyboard while it holds the focus.
 *
 * The modifier is a no-op where there is no holder — on Android, and in a
 * preview or a test that mounts a screen without a shell around it.
 */
@Composable
fun Modifier.keyboardOwnedByTextEntry(): Modifier {
    val holder = LocalKeyboardOwnerHolder.current ?: return this
    val publisher = remember { Any() }
    DisposableEffect(holder, publisher) {
        onDispose { holder.release(publisher) }
    }
    return this.onFocusChanged { state -> holder.publish(publisher, state.isFocused) }
}
