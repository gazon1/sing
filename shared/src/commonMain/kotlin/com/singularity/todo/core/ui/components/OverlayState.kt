package com.singularity.todo.core.ui.components

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlin.reflect.KClass

/**
 * State holder coordinating a single active sheet/dialog overlay, an overflow menu toggle,
 * and a [SnackbarHostState] for transient notifications.
 *
 * Used to replace the common pattern of three independent `remember` flags:
 * ```kotlin
 * // Before — three independent flags, easy to leave inconsistent
 * var showSheet by remember { mutableStateOf<Sheet?>(null) }
 * var overflowOpen by remember { mutableStateOf(false) }
 * val snackbarHostState = remember { SnackbarHostState() }
 *
 * // After — one holder, coordinated transitions
 * val overlay = rememberOverlayState<Sheet>()
 * overlay.show(Sheet.PickColor)
 * overlay.dismiss()
 * overlay.toggleOverflow()
 * ```
 *
 * @param S The sheet/dialog type, typically a sealed interface.
 */
@Stable
class OverlayState<S : Any> {
    private var active by mutableStateOf<S?>(null)
    private var overflowOpen by mutableStateOf(false)

    /** The currently active sheet/dialog, or `null` if none is shown. */
    val sheet: S? get() = active

    /** Whether the overflow menu is currently open. */
    val isOverflowOpen: Boolean get() = overflowOpen

    /** The [SnackbarHostState] for this overlay. */
    val snackbarHostState: SnackbarHostState = SnackbarHostState()

    /**
     * Shows the given sheet/dialog, automatically closing the overflow menu first.
     */
    fun show(sheet: S) {
        active = sheet
        overflowOpen = false
    }

    /** Dismisses any active sheet/dialog. */
    fun dismissSheet() {
        active = null
    }

    /**
     * Toggles the overflow menu. Opening the overflow menu automatically dismisses
     * any active sheet.
     */
    fun toggleOverflow() {
        overflowOpen = !overflowOpen
        if (overflowOpen) active = null
    }

    /** Closes the overflow menu. */
    fun dismissOverflow() {
        overflowOpen = false
    }

    /** Dismisses everything: both the active sheet and the overflow menu. */
    fun dismissAll() {
        active = null
        overflowOpen = false
    }
}

/**
 * Creates an [OverlayState] scoped to the current composable.
 *
 * The active sheet survives a configuration change: the holder saves the sheet
 * by the name of its class and reads it back when the composition is rebuilt. A
 * sheet this build cannot decode comes back as no sheet at all, the way
 * `navKeySaver` does it (`feature/nav/Nav3SavedState.kt`).
 *
 * A sheet that carries a payload — a `data class` rather than an object — is
 * not restored: the payload cannot be reconstructed from a name. The overflow
 * menu is not restored either: a menu that was open when the screen went away
 * is not a menu the user came back to.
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
 *   that no longer has that name restores no sheet — it closes, and it does
 *   not throw.
 * - **Refused:** a name that resolves to a class of another sheet hierarchy.
 *   The holder knows the type it expects at runtime — the function is
 *   `reified` for that reason — and a singleton that is not an instance of it
 *   is dropped like any other name this build cannot decode.
 *
 * @see rememberDialogState
 */
@Composable
inline fun <reified S : Any> rememberOverlayState(): OverlayState<S> =
    rememberSaveable(saver = overlayStateSaver(S::class)) { OverlayState() }

@PublishedApi
internal fun <S : Any> overlayStateSaver(expected: KClass<S>): Saver<OverlayState<S>, String> =
    Saver(
        save = { state -> state.sheet?.let { sheetClassName(it) } },
        restore = { className ->
            OverlayState<S>().apply { sheetByClassName(className, expected)?.let(::show) }
        },
    )
