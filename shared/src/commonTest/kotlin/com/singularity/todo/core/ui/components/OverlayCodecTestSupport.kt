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

/**
 * The entry the holder writes for a sheet — the bytes a rotation would hand over.
 *
 * The round trip says that the writer and the reader agree. This says what the
 * writer actually writes: the variant it names and the fields it carries, so a
 * change of the written shape cannot pass every round trip while breaking the
 * entries an older build wrote.
 */
internal fun <S : Any> savedEntry(
    saver: Saver<OverlayState<S>, String>,
    sheet: S,
): String {
    val state = OverlayState<S>().apply { show(sheet) }
    return checkNotNull(with(saver) { SaverScope { true }.save(state) })
}

/**
 * The envelope an entry carries, read back with the production format.
 */
internal fun envelopeOf(entry: String): OverlayEnvelope =
    StableJson.decodeFromString(
        OverlayEnvelope.serializer(),
        entry.removePrefix(OVERLAY_ENTRY_MARKER),
    )
