package com.singularity.todo.core.ui.components

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import com.singularity.todo.core.serialization.StableJson
import kotlinx.serialization.json.JsonObject

/**
 * The shared moves of a codec test: put a sheet through the saver, and craft
 * an entry this build cannot read.
 */
internal fun <S : Any> roundTripSheet(
    saver: Saver<OverlayState<S>, String>,
    sheet: S,
): S? {
    val state = OverlayState<S>().apply { show(sheet) }
    val saved = with(saver) { SaverScope { true }.save(state) }
    return saver.restore(checkNotNull(saved))?.sheet
}

/**
 * Restores an entry that was written by hand — the way a saved state from
 * another build arrives.
 */
internal fun <S : Any> restoreEntry(
    saver: Saver<OverlayState<S>, String>,
    entry: String,
): S? = saver.restore(entry)?.sheet

/**
 * An entry that names [variant] and carries [payload].
 */
internal fun entryFor(
    variant: String,
    payload: JsonObject? = null,
    version: Int = OVERLAY_FORMAT_VERSION,
): String =
    OVERLAY_ENTRY_MARKER +
        StableJson.encodeToString(
            OverlayEnvelope.serializer(),
            OverlayEnvelope(version = version, variant = variant, payload = payload),
        )
