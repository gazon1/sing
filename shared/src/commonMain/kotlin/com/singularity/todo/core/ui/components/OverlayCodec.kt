package com.singularity.todo.core.ui.components

import com.singularity.todo.core.serialization.StableJson
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The saved-state contract of an overlay hierarchy that has payload-bearing variants.
 *
 * A payload-bearing variant is a `data class`: it carries an id, a name, a
 * query. A class name cannot bring it back — the name says which variant it
 * was, not what it was carrying — so a codec says both.
 *
 * The contract is explicit on purpose:
 *
 * - the **variant id** is a stable string the codec chooses. It is not a class
 *   name, so renaming the class does not lose the saved state; and it names the
 *   hierarchy that owns it (`tags/rename`), because the saved entry carries no
 *   hierarchy of its own and two hierarchies must not answer to the same word;
 * - the **payload** is the smallest set of fields the variant needs, encoded
 *   as JSON;
 * - the **version** is written by the holder, not by the codec: a build that
 *   does not know the version drops the entry.
 *
 * A codec never reads a repository and never launches anything: the restore
 * path is synchronous, so a payload that names an entity is an id, and the
 * screen resolves it after the composition is back.
 */
interface OverlayCodec<S : Any> {
    /**
     * The variant of [sheet] in a form that can be saved.
     *
     * Returns null for a variant that carries no payload — a `data object` —
     * and the holder saves that one by the name of its class, the way it has
     * always saved it.
     */
    fun encode(sheet: S): OverlayVariant?

    /**
     * Rebuilds the variant named [variantId] from [payload].
     *
     * Returns null when the variant is unknown, when the payload is
     * malformed, or when a required field is missing. The holder then shows
     * no sheet at all: a dialog with an empty payload is worse than no
     * dialog.
     */
    fun decode(
        variantId: String,
        payload: JsonObject?,
    ): S?
}

/**
 * One overlay variant as it is saved: a stable id and its payload.
 */
data class OverlayVariant(val id: String, val payload: JsonObject? = null)

/**
 * The marker of a saved payload-bearing overlay.
 *
 * A class name cannot start with `{`, so the marker tells the two kinds of
 * saved entry apart. It is internal so that a test can craft an entry this
 * build cannot read.
 */
internal const val OVERLAY_ENTRY_MARKER = "overlay:"

/**
 * The version of the payload contract.
 *
 * A build that meets a version it does not know drops the entry: the saved
 * state is a convenience, and a convenience that cannot be read is not worth
 * a crash.
 */
internal const val OVERLAY_FORMAT_VERSION = 1

/**
 * The largest saved entry the holder writes, in characters (UTF-16 code
 * units) — the unit the platform counts the entry in, because the entry
 * travels as a string.
 *
 * The saved state is not a database: the platform hands it over in a
 * transaction that has a size limit, and an entry that does not fit takes the
 * whole save down with it. A payload is an id, a name or a query — a few
 * hundred characters — so a few thousand are generous, and the bound is here
 * for the payload nobody thought of.
 */
internal const val OVERLAY_ENTRY_MAX_LENGTH = 4096

@Serializable
internal data class OverlayEnvelope(val version: Int, val variant: String, val payload: JsonObject? = null)

/**
 * Encodes a variant into the string the holder saves, or null when the entry
 * is too large to save.
 *
 * An entry that does not fit in [OVERLAY_ENTRY_MAX_LENGTH] is not written at
 * all: the overlay does not come back, which is the same answer the holder
 * gives to an entry it cannot read. A truncated payload would be worse than
 * none — it would restore a dialog about something the person never chose.
 */
internal fun encodeOverlayVariant(variant: OverlayVariant): String? {
    val encoded =
        OVERLAY_ENTRY_MARKER +
            StableJson.encodeToString(
                OverlayEnvelope.serializer(),
                OverlayEnvelope(
                    version = OVERLAY_FORMAT_VERSION,
                    variant = variant.id,
                    payload = variant.payload,
                ),
            )

    return if (encoded.length <= OVERLAY_ENTRY_MAX_LENGTH) encoded else null
}

/**
 * Decodes an entry this build wrote, or null when it cannot be read: an
 * unknown version, a malformed entry, or a variant the codec does not know.
 */
internal fun <S : Any> decodeOverlayVariant(
    encoded: String,
    codec: OverlayCodec<S>,
): S? {
    val envelope =
        runCatching { StableJson.decodeFromString(OverlayEnvelope.serializer(), encoded) }.getOrNull() ?: return null
    if (envelope.version != OVERLAY_FORMAT_VERSION) return null
    return runCatching { codec.decode(envelope.variant, envelope.payload) }.getOrNull()
}

/**
 * Decodes a saved payload into its DTO, or null when the payload is malformed
 * or a required field is missing.
 */
internal fun <T> decodePayload(
    payload: JsonObject?,
    deserializer: DeserializationStrategy<T>,
): T? =
    payload?.let { element ->
        runCatching { StableJson.decodeFromJsonElement(deserializer, element) }.getOrNull()
    }
