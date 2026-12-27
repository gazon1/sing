package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.singularity.todo.core.datastore.catchDataStoreIoError
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileSystem
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

/**
 * The preview cache: one entry per address, and one image per entry that has one.
 *
 * ## Why the address is the key, not the task
 *
 * Two tasks can quote the same article, and one task's title is edited while it is
 * open. Keying by address means the second task costs nothing, and an edit that keeps
 * the address reuses the preview instead of fetching the page again — which is the
 * whole reason this is cached rather than fetched on every opening.
 *
 * ## What is stored, and what is not
 *
 * The four fields the card renders, plus when they were read. **No HTML**: the page body
 * is parsed and dropped, and what survives is what the page said about itself. An image
 * is the one thing kept as bytes, on disk, because it is the thing that is not
 * re-derivable from the rest of the entry. Every field is cut to what the card can hold
 * before it is written — a page is untrusted input, and its own ideas about how long a
 * description may be are not this store's problem. The stored form itself is
 * [PreviewRecordCodec]'s business, not this class's.
 *
 * ## Expiry
 *
 * An entry older than [REFRESH_AFTER_MILLIS] is stale but is still shown while it is
 * refreshed, so a page that is briefly unreachable does not blank a card that was
 * working. The refresh happens at most once per [REFRESH_AFTER_MILLIS] per address,
 * which is what keeps navigation from re-fetching: opening the same task twice in a
 * minute reads the cache twice and fetches once.
 *
 * ## The image belongs to the address the page named
 *
 * A refresh may name a different picture. The old file is deleted when that happens, so
 * a card cannot show yesterday's picture beside today's title.
 *
 * ## Dismissal belongs to the address
 *
 * Hiding a preview hides *that address*, not that task. The card is a property of "task
 * with this link in its title", and the same link in another task is the same thing the
 * user already dismissed. It is also why dismissing writes nothing to the task: the
 * title keeps its address, and the address remains tappable — the requirement that a
 * hidden preview must not change the text is structural here, because nothing here can
 * reach a task row.
 *
 * @param dataStore the settings store. A preview is a few hundred bytes of text and
 *   belongs there rather than in a table of its own: a table would need a migration, a
 *   profile question and a sync decision for data that is derived and disposable.
 * @param fileSystem where an image is kept.
 * @param imageDir the directory images are written into, resolved by the graph.
 * @param clock the injected clock, so expiry is testable.
 */
class LinkPreviewCache(
    private val dataStore: DataStore<Preferences>,
    private val fileSystem: FileSystem,
    private val imageDir: String,
    private val clock: kotlin.time.Clock,
) {
    /**
     * What storing a preview displaced.
     *
     * @property evicted how many entries the bound dropped. The files that belonged to
     *   them were deleted by [put] itself — the count is for the caller's own bookkeeping
     *   and for a test to assert against.
     */
    data class PutOutcome(val evicted: Int)

    private val codec = PreviewRecordCodec()
    private val filesAndEntries = Mutex()

    // A cover interrupted after metadata was published can resume within the freshness window.
    private val pendingImages = mutableMapOf<String, PendingImage>()
    private val imageVersions = MutableStateFlow(emptyMap<String, Long>())
    private var latestImageVersion = 0L

    /** The cached entry for [key], or null when there is none. Never fetches. */
    fun observe(key: String): Flow<LinkPreview?> =
        dataStore.data
            .catchDataStoreIoError()
            .map { prefs -> prefs[codec.entryKey(key)]?.let(codec::decode) }

    /** Whether [key]'s preview was dismissed. */
    fun observeHidden(key: String): Flow<Boolean> =
        dataStore.data
            .catchDataStoreIoError()
            .map { prefs -> prefs[codec.hiddenKey(key)] != null }

    /** Whether there is a stored entry at all, stale or fresh. */
    suspend fun cached(key: String): LinkPreview? = observe(key).first()

    /** Re-read when the metadata changes or its image write finishes. */
    internal fun observeReady(key: String): Flow<LinkPreviewState.Ready?> =
        combine(observe(key).distinctUntilChanged(), imageVersions.map { it[key] }.distinctUntilChanged()) { _, _ ->
            ready(key)
        }.distinctUntilChanged()

    internal suspend fun ready(key: String): LinkPreviewState.Ready? =
        filesAndEntries.withLock {
            cached(key)?.let { preview ->
                LinkPreviewState.Ready(
                    preview,
                    preview.imageUrl
                        ?.takeIf { it.isNotBlank() }
                        ?.let { imagePathOrNull(key) }
                        ?.let { LocalPreviewImage(it, imageVersions.value[key] ?: 0L) },
                )
            }
        }

    internal suspend fun pendingImageUrl(key: String): String? = filesAndEntries.withLock { pendingImages[key]?.url }

    internal suspend fun discardPendingImage(
        key: String,
        expectedImageUrl: String,
    ) {
        filesAndEntries.withLock {
            currentCoroutineContext().ensureActive()
            pendingImages.remove(key, expectedImageUrl.pendingImage())
        }
    }

    /** Whether the entry for [key] was read recently enough to leave alone. */
    suspend fun isFresh(key: String): Boolean {
        val entry = cached(key) ?: return false
        return clock.now().toEpochMilliseconds() - entry.fetchedAt < REFRESH_AFTER_MILLIS
    }

    /**
     * Stores [preview] under its own key, replacing any previous entry.
     *
     * Two files can lose their owner here, and both are deleted: the picture of the
     * entry this write replaced, when the new entry names a different one, and the
     * pictures of whatever the bound pushed out. Deleting them is this method's job
     * because it is the only one that knows *which* entries are gone — a caller told
     * "these addresses went" would have to remember to turn an address back into a key,
     * and the first version of this got that wrong and leaked every evicted file.
     */
    suspend fun put(preview: LinkPreview): PutOutcome =
        filesAndEntries.withLock {
            val caller = currentCoroutineContext()
            caller.ensureActive()
            // DataStore can commit before its caller resumes. Finish the matching
            // cover bookkeeping and deletions even if that caller is cancelled.
            val outcome = withContext(NonCancellable) { writeEntry(preview) }
            caller.ensureActive()
            outcome
        }

    private suspend fun writeEntry(preview: LinkPreview): PutOutcome {
        var evictedKeys = emptyList<String>()
        var pendingImage: PendingImage? = null
        val key = PreviewUrls.keyOf(preview.url)
        val entry = preview.clamped()
        dataStore.edit { prefs ->
            val previous = prefs[codec.entryKey(key)]?.let(codec::decode)
            // If the old file cannot be removed, keep the new text and leave the
            // image absent so that file cannot be read for the replacement entry.
            val current =
                if (previous?.imageUrl == preview.imageUrl || deleteImage(key)) {
                    entry
                } else {
                    entry.copy(imageUrl = null)
                }
            prefs[codec.entryKey(key)] = codec.encode(current)
            pendingImage = preview.imageUrl?.takeUnless { current.imageUrl.isNullOrBlank() }?.pendingImage()
            evictedKeys = evictOldest(prefs)
        }
        val image = pendingImage
        if (image == null) pendingImages.remove(key) else pendingImages[key] = image
        val evicted = evictedKeys.toSet()
        pendingImages.keys.removeAll(evicted)
        imageVersions.value -= evicted
        for (evictedKey in evictedKeys) deleteImage(evictedKey)
        return PutOutcome(evicted = evictedKeys.size)
    }

    /** True when no old file remains. An already absent file counts as removed. */
    private suspend fun deleteImage(key: String): Boolean =
        runCatchingCancellable {
            val path = imagePath(key)
            fileSystem.delete(path) || !fileSystem.exists(path)
        }.getOrDefault(false)

    /**
     * Drops the oldest records once there are more than [MAX_ENTRIES].
     *
     * A bound rather than an expiry alone: a preview is only re-read when a task names
     * the address, so an entry nothing points at would otherwise sit in the store
     * forever. The dismissed records are bounded the same way — a flag is small, but a
     * person who dismissed many previews over a year would still carry every one.
     *
     * @return the **keys** of the entries removed, so the caller can delete their
     *   images. Keys, not addresses: the caller deletes a file by key, and a list of
     *   addresses would have to be converted back — which is exactly the mistake that
     *   leaked every evicted file.
     */
    private fun evictOldest(prefs: MutablePreferences): List<String> {
        val entries =
            prefs
                .asMap()
                .filterKeys { codec.isEntryKey(it) }
                .mapNotNull { (key, value) ->
                    val decoded = (value as? String)?.let(codec::decode) ?: return@mapNotNull null
                    codec.urlKeyOf(key) to decoded.fetchedAt
                }
        val dropped = entries.sortedBy { it.second }.take((entries.size - MAX_ENTRIES).coerceAtLeast(0))
        dropped.forEach { (key, _) -> prefs.remove(codec.entryKey(key)) }
        evictOldestDismissals(prefs, codec)
        return dropped.map { it.first }
    }

    /**
     * Publishes a complete image only while [key] still expects [expectedImageUrl].
     */
    internal suspend fun putImage(
        key: String,
        expectedImageUrl: String,
        bytes: ByteArray,
    ): String? =
        filesAndEntries.withLock {
            val caller = currentCoroutineContext()
            caller.ensureActive()
            if (pendingImages[key] != expectedImageUrl.pendingImage() ||
                cached(key)?.imageUrl != expectedImageUrl.take(MAX_URL_CHARS)
            ) {
                return@withLock null
            }
            fileSystem.ensureDir(imageDir)
            caller.ensureActive()
            val path = imagePath(key)
            val temporary = "$path.tmp"
            try {
                fileSystem.writeBytes(temporary, bytes)
                caller.ensureActive()
                withContext(NonCancellable) {
                    fileSystem.move(temporary, path)
                    pendingImages.remove(key)
                    latestImageVersion += 1
                    imageVersions.value += key to latestImageVersion
                }
            } finally {
                withContext(NonCancellable) { runCatchingCancellable { fileSystem.delete(temporary) } }
            }
            caller.ensureActive()
            path
        }

    /** The local image for [key], or null when none was stored. */
    suspend fun imagePathOrNull(key: String): String? =
        runCatchingCancellable {
            val path = imagePath(key)
            if (fileSystem.exists(path)) path else null
        }.getOrNull()

    /**
     * Where [key]'s image would be.
     *
     * Pure and stable, so a reader that only wants to *try* loading an image does not pay
     * for an existence check on every emission — the image loader reports a missing file
     * as a failed load, which is the same answer.
     */
    fun imagePath(key: String): String = "$imageDir/${codec.fileName(key)}.img"

    /**
     * Records that the user dismissed [key]'s preview.
     *
     * The bound is enforced here, not only on the next [put]: a person who dismisses
     * cards and never opens a new page writes no entries at all, so a limit that lived
     * only in the write path would never run for them. The trimming is inside the same
     * `edit`, so the store never holds more than [MAX_ENTRIES] of them.
     */
    suspend fun hide(key: String) {
        dataStore.edit { prefs ->
            prefs[codec.hiddenKey(key)] = HIDDEN
            evictOldestDismissals(prefs, codec)
        }
    }

    companion object {
        /** How long an entry is trusted before it is refreshed in the background. */
        const val REFRESH_AFTER_MILLIS: Long = 6 * 60 * 60 * 1000L

        /** How many bytes of image a preview accepts. A card is a few hundred px wide. */
        const val MAX_IMAGE_BYTES: Int = 512 * 1024

        /** How many bytes of HTML are read before parsing metadata out of it. */
        const val MAX_PAGE_BYTES: Int = 512 * 1024

        /**
         * How many addresses the cache keeps.
         *
         * Far more than a person keeps in titles, and small enough that a store never
         * meant to hold a table cannot grow into one.
         */
        const val MAX_ENTRIES: Int = 500

        /** A title the card renders in two lines; anything more is not shown anyway. */
        const val MAX_TITLE_CHARS: Int = 300

        /** A site name is a name, not a sentence. */
        const val MAX_SITE_CHARS: Int = 120

        /** A description the card renders in two lines. */
        const val MAX_DESCRIPTION_CHARS: Int = 400

        /** An address longer than this is not one a page would usefully name. */
        const val MAX_URL_CHARS: Int = 2048

        private const val HIDDEN = "1"
    }
}

private data class PendingImage(val url: String?, val fullUrlDigest: ByteString?)

/** Match the full URL on the first fetch without retaining oversized URLs for retries. */
private fun String.pendingImage(): PendingImage =
    if (length <= LinkPreviewCache.MAX_URL_CHARS) {
        PendingImage(url = this, fullUrlDigest = null)
    } else {
        PendingImage(url = null, fullUrlDigest = encodeUtf8().sha256())
    }

/** Drops dismissal records past the cache bound. */
private fun evictOldestDismissals(
    prefs: MutablePreferences,
    codec: PreviewRecordCodec,
) {
    val hidden = prefs.asMap().keys.filter { codec.isHiddenKey(it) }
    if (hidden.size <= LinkPreviewCache.MAX_ENTRIES) return
    // Dismissals have no timestamp, so key order determines which ones go.
    hidden
        .sortedBy { it.name }
        .take(hidden.size - LinkPreviewCache.MAX_ENTRIES)
        .forEach { prefs.remove(it) }
}

/** A copy with fields limited to the size the card can hold. */
private fun LinkPreview.clamped(): LinkPreview =
    copy(
        title = title.take(LinkPreviewCache.MAX_TITLE_CHARS),
        siteName = siteName?.take(LinkPreviewCache.MAX_SITE_CHARS),
        description = description?.take(LinkPreviewCache.MAX_DESCRIPTION_CHARS),
        imageUrl = imageUrl?.take(LinkPreviewCache.MAX_URL_CHARS),
    )
