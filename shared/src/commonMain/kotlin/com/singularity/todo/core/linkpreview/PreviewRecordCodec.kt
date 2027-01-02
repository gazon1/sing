package com.singularity.todo.core.linkpreview

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * What one cache entry holds on disk.
 *
 * The stored form is more than what the card shows: it also carries the **image id**
 * — the name of the file this entry's picture lives in — and the **last time the
 * entry was used**, which is what the eviction order is built on.
 *
 * @property imageId the file this entry's picture lives in, or null when the entry has
 *   no picture of its own. The id is immutable: a new picture is a new file.
 * @property lastAccessedAt when the entry was last used. A record written before this
 *   field existed reads as the moment it was fetched.
 */
internal data class PreviewRecord(
    val url: String,
    val siteName: String?,
    val title: String,
    val description: String?,
    val imageUrl: String?,
    val fetchedAt: Long,
    val imageId: String?,
    val lastAccessedAt: Long,
) {
    /** What the card shows. */
    fun toPreview(): LinkPreview =
        LinkPreview(
            url = url,
            siteName = siteName,
            title = title,
            description = description,
            imageUrl = imageUrl,
            fetchedAt = fetchedAt,
        )
}

/**
 * How one preview is written into the preferences store, and read back.
 *
 * ## Why this is its own type
 *
 * The cache's job is *policy* — what is fresh, what is evicted, what an image belongs
 * to. Turning an entry into a string and back is a separate job, and keeping it apart
 * means the policy is not read through a JSON reader on every other line.
 *
 * ## Why JSON
 *
 * The value is a few nullable strings and two timestamps. A preferences store holds
 * strings, a hand-rolled delimiter format would have to escape whatever characters the
 * strings happen to contain — a page may put a newline or a "|" in a title — and JSON
 * already answers that. "ignoreUnknownKeys" means a field added by a later build does
 * not make an older one drop the whole entry.
 *
 * ## Why the key is not stored
 *
 * The address is the preferences key, so it is not repeated inside the value: one copy
 * is one thing to keep consistent.
 *
 * ## Why an older record still reads
 *
 * A record written before the image id and the last-used stamp existed must still be
 * understood: a missing image id means "no picture of its own", and a missing
 * last-used stamp means "fetched at", which is the truth about an entry nobody has
 * used yet. Neither is a reason to throw the entry away — the cache is derived data,
 * and throwing it away would throw away the user's pages with it.
 */
internal class PreviewRecordCodec {
    private val json = Json { ignoreUnknownKeys = true }

    /** The preferences key a preview is stored under. */
    fun entryKey(urlKey: String) = stringPreferencesKey("$ENTRY_PREFIX$urlKey")

    /** The preferences key a dismissal is stored under. */
    fun hiddenKey(urlKey: String) = stringPreferencesKey("$HIDDEN_PREFIX$urlKey")

    /** Whether [key] is one of this codec's entry keys. */
    fun isEntryKey(key: Preferences.Key<*>): Boolean = key.name.startsWith(ENTRY_PREFIX)

    /** Whether [key] is one of this codec's dismissal keys. */
    fun isHiddenKey(key: Preferences.Key<*>): Boolean = key.name.startsWith(HIDDEN_PREFIX)

    /** The address part of an entry key, for an entry that is about to be evicted. */
    fun urlKeyOf(key: Preferences.Key<*>): String = key.name.removePrefix(ENTRY_PREFIX)

    /** The stored form of [record]. */
    fun encode(record: PreviewRecord): String =
        buildJsonObject {
            put("url", JsonPrimitive(record.url))
            record.siteName?.let { put("site", JsonPrimitive(it)) }
            put("title", JsonPrimitive(record.title))
            record.description?.let { put("description", JsonPrimitive(it)) }
            record.imageUrl?.let { put("image", JsonPrimitive(it)) }
            put("fetchedAt", JsonPrimitive(record.fetchedAt))
            record.imageId?.let { put("imageId", JsonPrimitive(it)) }
            put("lastAccessedAt", JsonPrimitive(record.lastAccessedAt))
        }.toString()

    /** The record [raw] holds, or null when it is not one this build understands. */
    fun decode(raw: String): PreviewRecord? =
        runCatching {
            val obj: JsonObject = json.parseToJsonElement(raw).jsonObject
            val fetchedAt = obj["fetchedAt"]?.jsonPrimitive?.longOrNull ?: 0L
            PreviewRecord(
                url = obj["url"]?.jsonPrimitive?.content ?: return@runCatching null,
                siteName = obj["site"]?.jsonPrimitive?.content,
                title = obj["title"]?.jsonPrimitive?.content.orEmpty(),
                description = obj["description"]?.jsonPrimitive?.content,
                imageUrl = obj["image"]?.jsonPrimitive?.content,
                fetchedAt = fetchedAt,
                imageId = obj["imageId"]?.jsonPrimitive?.content,
                // A record written before the stamp existed was last used when it was
                // fetched, which is the truth about it.
                lastAccessedAt = obj["lastAccessedAt"]?.jsonPrimitive?.longOrNull ?: fetchedAt,
            )
        }.getOrNull()

    private companion object {
        const val ENTRY_PREFIX = "link_preview.v1."
        const val HIDDEN_PREFIX = "link_preview.hidden."
    }
}
