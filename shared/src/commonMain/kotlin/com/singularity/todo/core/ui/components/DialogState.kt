package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * State holder for a single active dialog/sheet overlay.
 *
 * ```
 * val dialogs = rememberDialogState<ActiveDialog>()
 *
 * dialogs.show(ActiveDialog.ConfirmDelete)
 * dialogs.dismiss()
 * dialogs.active  // currently shown dialog, or null
 * ```
 *
 * @param T The dialog/sheet type, typically a sealed interface.
 */
@Stable
class DialogState<T : Any> {
    private var current: T? by mutableStateOf(null)

    /** The currently active dialog, or `null` if none is shown. */
    val active: T? get() = current

    /** Shows the given dialog. */
    fun show(dialog: T) {
        current = dialog
    }

    /** Dismisses any active dialog. */
    fun dismiss() {
        current = null
    }
}

/**
 * Creates a [DialogState] scoped to the current composable.
 *
 * The active dialog survives a configuration change: the holder saves the
 * dialog by the name of its class and reads it back when the composition is
 * rebuilt. A dialog this build cannot decode comes back as no dialog at all,
 * the way `navKeySaver` does it (`feature/nav/Nav3SavedState.kt`).
 *
 * A dialog that carries a payload — a `data class` rather than an object — is
 * not restored: the payload cannot be reconstructed from a name.
 *
 * @see rememberOverlayState
 */
@Composable
fun <T : Any> rememberDialogState(): DialogState<T> = rememberSaveable(saver = dialogStateSaver()) { DialogState() }

private fun <T : Any> dialogStateSaver(): Saver<DialogState<T>, String> =
    Saver(
        save = { state -> state.active?.let { sheetClassName(it) } },
        restore = { className ->
            DialogState<T>().apply { sheetByClassName<T>(className)?.let(::show) }
        },
    )
