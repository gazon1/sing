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
 * State holder coordinating a single active sheet/dialog overlay.
 *
 * Used to replace the common pattern of an independent `remember` flag:
 * ```kotlin
 * // Before — a flag per screen, easy to leave inconsistent
 * var showSheet by remember { mutableStateOf<Sheet?>(null) }
 *
 * // After — one holder
 * val overlay = rememberOverlayState<Sheet>()
 * overlay.show(Sheet.PickColor)
 * overlay.dismissSheet()
 * ```
 *
 * @param S The sheet/dialog type, typically a sealed interface.
 */
@Stable
class OverlayState<S : Any> {
    private var active by mutableStateOf<S?>(null)

    /** The currently active sheet/dialog, or `null` if none is shown. */
    val sheet: S? get() = active

    /**
     * Shows the given sheet/dialog.
     */
    fun show(sheet: S) {
        active = sheet
    }

    /** Dismisses any active sheet/dialog. */
    fun dismissSheet() {
        active = null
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
 * A sheet that carries a payload — a `data class` rather than an object —
 * needs a [codec]: the class name says which variant it was, not what it was
 * carrying. A holder given a codec saves such a sheet by a stable variant id
 * and the payload the codec defines; a holder without one cannot restore it,
 * and the sheet comes back as no sheet at all.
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
 * A codec is read the same way: an unknown variant, a version this build does
 * not know, a malformed payload or a missing field restores no sheet, and
 * never throws.
 *
 * A payload that is too large to save is not written at all. The saved state
 * travels to the platform in a transaction that has a size limit of the
 * platform's own, and this holder does not measure it; what it does is keep
 * every entry it writes under a bound of its own, and drop the entry that
 * goes over it. The overlay does not come back, and a truncated payload never
 * stands in for the real one.
 */
@Composable
inline fun <reified S : Any> rememberOverlayState(codec: OverlayCodec<S>? = null): OverlayState<S> =
    rememberSaveable(saver = overlayStateSaver(S::class, codec)) { OverlayState() }

/**
 * The entry the holder saves for [sheet], or null when there is nothing to save.
 *
 * A sheet that carries no payload is saved by the name of its class, the way
 * it has always been saved; a sheet that carries one is saved by the stable id
 * and the payload the codec defines. A variant whose entry is too large to
 * save is not saved at all: the overlay does not come back.
 */
private fun <S : Any> saveEntry(
    sheet: S?,
    codec: OverlayCodec<S>?,
): String? {
    if (sheet == null) return null
    if (codec == null) return sheetClassName(sheet)
    return when (val encoding = codec.encode(sheet)) {
        OverlayEncoding.ClassName -> sheetClassName(sheet)
        is OverlayEncoding.Payload -> encodeOverlayVariant(encoding.variant)
    }
}

@PublishedApi
internal fun <S : Any> overlayStateSaver(
    expected: KClass<S>,
    codec: OverlayCodec<S>? = null,
): Saver<OverlayState<S>, String> =
    Saver(
        save = { state -> saveEntry(state.sheet, codec) },
        restore = { saved ->
            val sheet: S? =
                if (saved.startsWith(OVERLAY_ENTRY_MARKER)) {
                    codec?.let { decodeOverlayVariant(saved.removePrefix(OVERLAY_ENTRY_MARKER), it) }
                } else {
                    sheetByClassName(saved, expected)
                }
            OverlayState<S>().apply { sheet?.let(::show) }
        },
    )
