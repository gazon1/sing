package com.singularity.todo.core.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlin.reflect.KClass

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
 * ## What the restoration is, and what it is not
 *
 * It restores transient UI state; it is not a serialization format and not a
 * persistence contract.
 *
 * - **Supported:** a configuration change, and Android's saved-instance-state
 *   restoration, within a build that still knows the name.
 * - **Not guaranteed:** across an app upgrade, a class rename, a package
 *   change. The name is the class name of the build that wrote it, so a build
 *   that no longer has that name restores no dialog — it closes, and it does
 *   not throw.
 * - **Refused:** a name that resolves to a class of another sheet hierarchy.
 *   The holder knows the type it expects at runtime — the function is
 *   `reified` for that reason — and a singleton that is not an instance of it
 *   is dropped like any other name this build cannot decode.
 *
 * @see rememberOverlayState
 */
@Composable
inline fun <reified T : Any> rememberDialogState(): DialogState<T> =
    rememberSaveable(saver = dialogStateSaver(T::class)) { DialogState() }

@PublishedApi
internal fun <T : Any> dialogStateSaver(expected: KClass<T>): Saver<DialogState<T>, String> =
    Saver(
        save = { state -> state.active?.let { sheetClassName(it) } },
        restore = { className ->
            DialogState<T>().apply { sheetByClassName(className, expected)?.let(::show) }
        },
    )
