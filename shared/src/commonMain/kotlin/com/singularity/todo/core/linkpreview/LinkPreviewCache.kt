package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import co.touchlab.kermit.Logger
import com.singularity.todo.core.datastore.catchDataStoreIoError
import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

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
 * The four fields the card renders, plus when they were read and when they were last
 * used. **No HTML**: the page body is parsed and dropped, and what survives is what
 * the page said about itself. An image is the one thing kept as bytes, on disk,
 * because it is the thing that is not re-derivable from the rest of the entry. Every
 * field is cut to what the card can hold before it is written — a page is untrusted
 * input, and its own ideas about how long a description may be are not this store's
 * problem. The stored form itself is [PreviewRecordCodec]'s business, not this
 * class's.
 *
 * ## Three policies, and they are not the same policy
 *
 * - **Freshness** ([REFRESH_AFTER_MILLIS]): how long an entry may be shown without
 *   being fetched again. A stale entry is still shown while it is refreshed, so a
 *   page that is briefly unreachable does not blank a card that was working.
 * - **Retention** ([MAX_RETENTION_MILLIS]): how long an entry nobody has used may
 *   stay. An entry past this age is dropped, whether or not the cache is full.
 * - **Count** ([MAX_ENTRIES]): how many entries the cache holds. Past this many, the
 *   least recently used go first.
 *
 * The six-hour freshness threshold is not a retention age: an entry older than six
 * hours is refreshed, not deleted, and stays until retention or the count bound says
 * otherwise.
 *
 * ## The picture belongs to the entry that names it
 *
 * The metadata of an entry names the **file** its picture lives in, and that file is
 * named by an id that never changes: a new picture is a new file, and the old one is
 * deleted only after the metadata has stopped pointing at it. So a card cannot show
 * yesterday's picture beside today's title, and a reader never sees a file change
 * under it.
 *
 * ## The picture that is on its way
 *
 * An entry that names a picture it does not have yet is **pending**: the address of
 * the picture is kept, and the bytes are fetched on the side. The pending picture is
 * an address and not a file — the bytes are written and published in one step, so
 * there is no half-written file waiting for a publication to name it, and no file on
 * the disk that the reconciler has to tell apart from an orphan.
 *
 * The two ends of the step are different on purpose. A publication that succeeds
 * takes the pending address away: the entry has its picture. A publication that is
 * rolled back keeps it: the picture is still missing, and the address is what lets
 * it be fetched again instead of being fetched again from the page.
 *
 * ## One owner, one process
 *
 * The files belong to this cache, and this cache is the only writer of them: every
 * operation that touches a file — a write, a delete, a listing — happens under the
 * lock below, so no two of them can decide about the same file at the same time.
 * That is what keeps the ownership protocol true inside the process.
 *
 * It says nothing about a second process. There is no cross-process lock and none is
 * claimed: the supported model is single-process ownership, and the reconciliation
 * is what brings the files and the metadata back into agreement after a process
 * died in the middle of the transition.
 *
 * ## The disk budget
 *
 * The count bound alone is not a disk budget: five hundred entries of half a
 * megabyte each are a quarter of a gigabyte. So the images have their own bound
 * ([MAX_IMAGE_TOTAL_BYTES]), and when it is passed the oldest pictures go first —
 * leaving their text behind, because a card with a title and no picture is a working
 * card.
 *
 * ## Dismissal belongs to the address
 *
 * Hiding a preview hides *that address*, not that task. The card is a property of
 * "task with this link in its title", and the same link in another task is the same
 * thing the user already dismissed. It is also why dismissing writes nothing to the
 * task: the title keeps its address, and the address remains tappable — the
 * requirement that a hidden preview must not change the text is structural here,
 * because nothing here can reach a task row.
 *
 * @param dataStore the settings store. A preview is a few hundred bytes of text and
 *   belongs there rather than in a table of its own: a table would need a migration, a
 *   profile question and a sync decision for data that is derived and disposable.
 * @param images where the pictures are kept. The cache owns the policy; the storage
 *   owns the bytes.
 * @param clock the injected clock, so expiry is testable.
 * @param newImageId names a new picture file. Ids are immutable, so two pictures
 *   never share one name and a published file is never overwritten.
 * @param maxImageBytes how many bytes the pictures may take together. The default is
 *   the budget the app runs with; a test may set another one.
 */
@Suppress("TooManyFunctions") // 24 functions: one cache, three policies, one entry
class LinkPreviewCache(
    private val dataStore: DataStore<Preferences>,
    private val images: PreviewImageStorage,
    private val clock: kotlin.time.Clock,
    private val newImageId: () -> String = { randomImageId() },
    private val maxImageBytes: Long = MAX_IMAGE_TOTAL_BYTES,
) {
    /**
     * What storing a preview displaced.
     *
     * @property evicted how many entries the bound dropped. The files that belonged to
     *   them were deleted by [put] itself — the count is for the caller's own
     *   bookkeeping and for a test to assert against.
     */
    data class PutOutcome(val evicted: Int)

    /** One stored entry, with the key it is stored under. */
    private data class Entry(val key: String, val record: PreviewRecord)

    private val codec = PreviewRecordCodec()
    private val filesAndEntries = Mutex()
    private val log: Logger = Logger.withTag("LinkPreviewCache")

    // A cover interrupted after metadata was published can resume within the freshness window.
    private val pendingImages = mutableMapOf<String, PendingImage>()
    private val imageVersions = MutableStateFlow(emptyMap<String, Long>())
    private var latestImageVersion = 0L

    /** The cached entry for [key], or null when there is none. Never fetches. */
    fun observe(key: String): Flow<LinkPreview?> =
        dataStore.data
            .catchDataStoreIoError()
            .map { prefs -> prefs[codec.entryKey(key)]?.let(codec::decode)?.toPreview() }

    /** Whether [key]'s preview was dismissed. */
    fun observeHidden(key: String): Flow<Boolean> =
        dataStore.data
            .catchDataStoreIoError()
            .map { prefs -> prefs[codec.hiddenKey(key)] != null }

    /** Whether there is a stored entry at all, stale or fresh. */
    suspend fun cached(key: String): LinkPreview? = observe(key).first()

    /** The stored record for [key], or null when there is none. */
    private suspend fun recordOf(key: String): PreviewRecord? =
        dataStore.data
            .catchDataStoreIoError()
            .first()[codec.entryKey(key)]
            ?.let(codec::decode)

    /** Re-read when the metadata changes or its image write finishes. */
    internal fun observeReady(key: String): Flow<LinkPreviewState.Ready?> =
        combine(observe(key).distinctUntilChanged(), imageVersions.map { it[key] }.distinctUntilChanged()) { _, _ ->
            ready(key)
        }.distinctUntilChanged()

    internal suspend fun ready(key: String): LinkPreviewState.Ready? =
        filesAndEntries.withLock {
            recordOf(key)?.let { record ->
                LinkPreviewState.Ready(
                    record.toPreview(),
                    record.imageId
                        ?.takeIf { images.exists(it) }
                        ?.let { LocalPreviewImage(images.pathOf(it), imageVersions.value[key] ?: 0L) },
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
        val entry = recordOf(key) ?: return false
        return clock.now().toEpochMilliseconds() - entry.fetchedAt < REFRESH_AFTER_MILLIS
    }

    /**
     * Stores [preview] under its own key, replacing any previous entry.
     *
     * Two files can lose their owner here, and both are deleted: the picture of the
     * entry this write replaced, when the new entry names a different one, and the
     * pictures of whatever the bound pushed out. Deleting them is this method's job
     * because it is the only one that knows *which* entries are gone — a caller told
     * "these addresses went" would have to remember to turn an address back into a
     * key, and the first version of this got that wrong and leaked every evicted file.
     *
     * The metadata is written first and the files are deleted after: a file nobody
     * points at any more is an orphan, and an orphan is a thing the reconciler can
     * clean up, while a file deleted too early is a picture a live entry still shows.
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
        val key = PreviewUrls.keyOf(preview.url)
        val entry = preview.clamped()
        val now = clock.now().toEpochMilliseconds()
        val evicted = mutableListOf<PreviewRecord>()
        val orphaned = mutableListOf<String>()
        var pendingImage: PendingImage? = null
        dataStore.edit { prefs ->
            val previous = prefs[codec.entryKey(key)]?.let(codec::decode)
            // The same picture keeps its file; a different one does not, because the
            // old file belongs to the picture the page used to name.
            //
            // The comparison is against the address as it was fetched, not as it is
            // stored: the stored address is cut to what the card can hold, so two
            // long addresses that share that cut are indistinguishable once stored —
            // and a change beyond the cut still replaces the picture.
            val samePicture = previous != null && previous.imageUrl == preview.imageUrl
            val record =
                PreviewRecord(
                    url = entry.url,
                    siteName = entry.siteName,
                    title = entry.title,
                    description = entry.description,
                    imageUrl = entry.imageUrl,
                    fetchedAt = entry.fetchedAt,
                    imageId = if (samePicture) previous.imageId else null,
                    // A refresh is not a use. The entry keeps the stamp of the last
                    // time it was really used, so a page that is fetched again in
                    // the background does not move to the back of the LRU order
                    // and does not extend its own retention. A new entry is used
                    // the moment it is written, because that is the only use it has
                    // ever had. A stamp from a clock that has since gone backwards
                    // is re-based by the sweep rather than trusted.
                    lastAccessedAt = previous?.lastAccessedAt ?: now,
                )
            prefs[codec.entryKey(key)] = codec.encode(record)
            if (!samePicture) previous?.imageId?.let { orphaned += it }
            pendingImage = preview.imageUrl?.takeUnless { it.isBlank() }?.pendingImage()
            evicted += sweep(prefs, now)
        }
        val image = pendingImage
        if (image == null) pendingImages.remove(key) else pendingImages[key] = image
        val dropped = evicted.toSet()
        pendingImages.keys.removeAll(dropped.map { PreviewUrls.keyOf(it.url) }.toSet())
        imageVersions.value -= dropped.map { PreviewUrls.keyOf(it.url) }.toSet()
        // The metadata is written; the files nobody points at any more can go.
        evicted.forEach { it.imageId?.let { id -> deleteImage(id) } }
        orphaned.forEach { deleteImage(it) }
        return PutOutcome(evicted = evicted.size)
    }

    /**
     * Publishes a complete image only while [key] still expects [expectedImageUrl].
     *
     * The order is the contract: the file is written whole first, the metadata is
     * pointed at it second, and the file it replaces is deleted third. A write that
     * finds the entry gone publishes nothing and deletes what it wrote, so an
     * eviction that lands while a picture is in flight leaves neither an orphan nor
     * a picture a live entry lost.
     *
     * The transition is finished even when the caller is cancelled. A cancellation
     * that arrives before the publication leaves the entry as it was and takes the
     * new file away again; one that arrives after it leaves the metadata and the
     * disk in agreement. Either way the caller hears about the cancellation: a
     * cancelled coroutine that was told the picture was published is a caller that
     * goes on to use a picture that was never published.
     */
    internal suspend fun putImage(
        key: String,
        expectedImageUrl: String,
        bytes: ByteArray,
    ): String? =
        filesAndEntries.withLock {
            val caller = currentCoroutineContext()
            caller.ensureActive()
            val expected = expectedImageUrl.take(MAX_URL_CHARS)
            if (pendingImages[key] != expectedImageUrl.pendingImage()) return@withLock null
            val record = recordOf(key) ?: return@withLock null
            if (record.imageUrl != expected) return@withLock null
            val imageId = newImageId()
            if (!images.write(imageId, bytes)) return@withLock null
            // The file is on the disk. From here on the transition has to end in
            // one of two states: published and owned by the entry, or deleted and
            // owned by nobody. A cancellation in between must not leave it in a
            // third one — a file that nobody points at and nobody cleans up until
            // the next start of the app.
            val publication =
                withContext(NonCancellable) {
                    publishImage(key, expected, imageId, record.imageId, caller)
                }
            // The transition is over. A caller that was cancelled hears about it.
            caller.ensureActive()
            publication
        }

    /**
     * Finishes the ownership transition of a picture that is already on the disk.
     *
     * It runs where a cancellation cannot interrupt it: the file is written, and
     * from here the transition has to end in a state the metadata and the disk
     * agree on. The caller is told about a cancellation afterwards, so the picture
     * is published and the coroutine is cancelled at the same time — which is what
     * the caller has to hear, because the caller may go on to use the picture.
     *
     * The store's own failure is not caught here: it belongs to the caller, and a
     * caller that never learned the result must not be told that everything went
     * well. What is caught is the state the transition ends in, and that is the
     * same whether the store answered or not — the bookkeeping runs in a `finally`
     * for that reason.
     *
     * @param previousImageId the picture the entry held before this one, so the file
     *   it names can go even when the store committed the change and failed before
     *   the caller learned of it.
     * @param caller the context of the caller, whose cancellation decides whether the
     *   publication may happen at all.
     */
    private suspend fun publishImage(
        key: String,
        expected: String,
        imageId: String,
        previousImageId: String?,
        caller: CoroutineContext,
    ): String? {
        // A caller that was cancelled before the publication leaves the entry as it
        // was: the bytes it wrote belong to nobody, so they go. The deletion runs
        // where a cancellation cannot interrupt it — the file must not survive the
        // cancellation that abandoned it.
        if (!caller.isActive) {
            deleteImage(imageId)
            caller.ensureActive()
        }
        var published = false
        var replaced: String? = null
        try {
            dataStore.edit { prefs ->
                val current = prefs[codec.entryKey(key)]?.let(codec::decode)
                if (current != null && current.imageUrl == expected) {
                    replaced = current.imageId
                    prefs[codec.entryKey(key)] = codec.encode(current.copy(imageId = imageId))
                    published = true
                }
            }
        } finally {
            // The transition ends here, whether the store answered or not. A store
            // that committed the change and failed afterwards leaves a record that
            // names the new picture: the file is owned then, and the picture the
            // entry gave up has to go. A store that failed before the change was
            // applied leaves a file nobody owns, and it goes too.
            if (!published && recordOf(key)?.imageId == imageId) {
                // The store committed the change and the caller never learned of
                // it: the entry shows this picture now, so the transition is
                // finished as if the publication had been read.
                published = true
                replaced = replaced ?: previousImageId
            }
            if (published) {
                pendingImages.remove(key)
                latestImageVersion += 1
                imageVersions.value += key to latestImageVersion
                // The old picture goes only now that the metadata points elsewhere.
                replaced?.takeIf { it != imageId }?.let { deleteImage(it) }
                enforceImageBudget()
            } else {
                // The entry is gone or names another picture: these bytes belong to
                // nobody, and a file nobody owns is an orphan.
                deleteImage(imageId)
            }
        }
        return if (published) images.pathOf(imageId) else null
    }

    /** The local image for [key], or null when none was stored. */
    suspend fun imagePathOrNull(key: String): String? =
        filesAndEntries.withLock {
            recordOf(key)?.imageId?.takeIf { images.exists(it) }?.let { images.pathOf(it) }
        }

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

    /**
     * Records that the entry for [key] was used.
     *
     * This is the signal the eviction order is built on, so it is written where a
     * preview is *shown* — not where it is observed. An observer that never shows
     * anything would keep every entry alive, and a card that is on screen would keep
     * itself alive; only a use does.
     *
     * The write is coalesced: a preview that is looked at again a minute later has
     * not become more used than it was, and the store is not written for every
     * recomposition that shows it again.
     *
     * The moment of the use is taken inside the lock, not before it. Two uses that
     * overlap — the second one starts while the first one waits for the lock — would
     * otherwise write their stamps in the order they *started*, and the older one
     * would land last: the entry would carry the stamp of a use that is older than
     * the use that really happened last, and the eviction order is built on that
     * stamp.
     */
    suspend fun markUsed(key: String) {
        filesAndEntries.withLock {
            val now = clock.now().toEpochMilliseconds()
            val record = recordOf(key) ?: return@withLock
            if (now - effectiveLastUsed(record.lastAccessedAt, now) < ACCESS_COALESCE_MILLIS) return@withLock
            dataStore.edit { prefs ->
                val current = prefs[codec.entryKey(key)]?.let(codec::decode) ?: return@edit
                prefs[codec.entryKey(key)] = codec.encode(current.copy(lastAccessedAt = now))
            }
        }
    }

    /**
     * Brings the files and the metadata back into agreement.
     *
     * A picture can be written and then never published — the process died between
     * the two — and a picture can be published and then not deleted, because the
     * process died between those. Both leave a file that nobody points at any more.
     * This finds those files and removes them, and leaves the files a live entry
     * points at alone.
     *
     * It also runs the age sweep, because a store that has been closed for a month
     * has entries nobody will ever come back to.
     */
    suspend fun reconcile() {
        filesAndEntries.withLock {
            val now = clock.now().toEpochMilliseconds()
            val referenced = allRecords().mapNotNull { it.record.imageId }.toSet()
            images.list().filterNot { it.id in referenced }.forEach { deleteImage(it.id) }
            val evicted = mutableListOf<PreviewRecord>()
            dataStore.edit { prefs -> evicted += sweep(prefs, now) }
            evicted.forEach { it.imageId?.let { id -> deleteImage(id) } }
            // An evicted entry takes its pending picture with it: the address of a
            // picture nobody is going to fetch is an address that belongs to
            // nobody. The write path drops it the same way.
            evicted.forEach { pendingImages.remove(PreviewUrls.keyOf(it.url)) }
            // The budget is enforced here too: a cache that was closed while it was
            // over budget stays over budget until something is written, and the
            // startup sweep is the point where that is noticed.
            enforceImageBudget()
        }
    }

    /**
     * Drops the entries the bounds say must go.
     *
     * Two bounds, in this order: the entries nobody has used for longer than the
     * retention age go first, and the count bound takes what is left over, oldest
     * use first. The order of the two matters only for which entries survive a
     * cache that is over both bounds, and it is the same order every time: the
     * abandoned ones are the abandoned ones whatever else is in the cache.
     *
     * @return the records that were removed, so their pictures can be deleted.
     */
    private fun sweep(
        prefs: MutablePreferences,
        now: Long,
    ): List<PreviewRecord> {
        val entries = entriesOf(prefs)
        val abandoned = entries.filter { now - effectiveLastUsed(it.record.lastAccessedAt, now) > MAX_RETENTION_MILLIS }
        abandoned.forEach { prefs.remove(codec.entryKey(it.key)) }
        val remaining = entries.filterNot { it in abandoned }
        val excess = remaining.size - MAX_ENTRIES
        val dropped = if (excess > 0) remaining.sortedWith(lastUsedOrder(now)).take(excess) else emptyList()
        dropped.forEach { prefs.remove(codec.entryKey(it.key)) }
        // A stamp from a clock that has since gone backwards says nothing about when
        // the entry was used, and an entry that says nothing must not be kept for
        // ever. Re-basing it to now lets it age like any other entry.
        entries
            .filterNot { it in abandoned || it in dropped }
            .filter { it.record.lastAccessedAt > now }
            .forEach { prefs[codec.entryKey(it.key)] = codec.encode(it.record.copy(lastAccessedAt = now)) }
        return (abandoned + dropped).map { it.record }
    }

    /**
     * Keeps the pictures inside the disk budget.
     *
     * The budget is a statement about the disk, so it is measured against the disk:
     * the files that are there, whoever owns them. A file a failed delete left
     * behind is still a file on disk, and it is counted until it is gone — a counter
     * that believed a failed delete worked would report a budget that is not met.
     *
     * The files nobody points at go first: they cost bytes and belong to nobody.
     * The files a live entry owns go next, oldest use first, and the metadata gives
     * up the picture before the file is deleted — so a reader never sees a picture on
     * its way out, and a cleanup never takes a file a retained entry still owns.
     * The text stays, because a card with a title and no picture is a working card.
     */
    private suspend fun enforceImageBudget() {
        val now = clock.now().toEpochMilliseconds()
        var files = images.list()
        var total = files.sumOf { it.sizeBytes }
        if (total <= maxImageBytes) return
        // The files nobody owns are worth nothing to anybody, and they are the
        // cheapest bytes to get back.
        val owners = ownersByImage()
        files.filter { it.id !in owners }.forEach { deleteImage(it.id) }
        // What is on disk now — not what the delete was supposed to do.
        files = images.list()
        total = files.sumOf { it.sizeBytes }
        if (total <= maxImageBytes) return
        val ownerByImage = ownersByImage()
        val oldestFirst =
            files.filter { it.id in ownerByImage }.sortedWith(
                compareBy(
                    { effectiveLastUsed(ownerByImage.getValue(it.id).record.lastAccessedAt, now) },
                    { it.id },
                ),
            )
        for (victim in oldestFirst) {
            if (total <= maxImageBytes) break
            giveUpImage(ownerByImage.getValue(victim.id), victim.id)
            // The file may still be there: a delete that failed leaves it, and a
            // file that is still there is still bytes the cache takes.
            files = images.list()
            total = files.sumOf { it.sizeBytes }
        }
        if (total > maxImageBytes) {
            log.w {
                "The preview images on disk still take $total bytes, over the budget of $maxImageBytes; " +
                    "the files that could not be deleted stay until the next sweep"
            }
        }
    }

    /** The entry that owns each image, by the image id. */
    private suspend fun ownersByImage(): Map<String, Entry> =
        allRecords().mapNotNull { entry -> entry.record.imageId?.let { it to entry } }.toMap()

    /**
     * Gives the picture [imageId] up and deletes the file.
     *
     * The metadata gives the picture up first, so a reader never sees a file on its
     * way out. An entry that has named another picture since has already given this
     * one up: the file is an orphan then, and nobody may keep it for a picture
     * nobody shows.
     */
    private suspend fun giveUpImage(
        owner: Entry,
        imageId: String,
    ) {
        val released = releaseImage(owner.key, imageId)
        deleteImage(imageId)
        if (released) {
            latestImageVersion += 1
            imageVersions.value += owner.key to latestImageVersion
        }
    }

    /**
     * Takes the picture [imageId] away from the entry stored under [key].
     *
     * The metadata gives up the file before the file is deleted, so a reader never
     * sees a picture that is on its way out. An entry that has named another picture
     * since is left alone: its ownership of this file is already gone, and taking it
     * again would throw away a picture it still shows.
     *
     * @return whether the entry owned this picture and gave it up.
     */
    private suspend fun releaseImage(
        key: String,
        imageId: String,
    ): Boolean {
        var released = false
        dataStore.edit { prefs ->
            val current = prefs[codec.entryKey(key)]?.let(codec::decode)
            if (current != null && current.imageId == imageId) {
                prefs[codec.entryKey(key)] = codec.encode(current.copy(imageId = null))
                released = true
            }
        }
        return released
    }

    /** Every entry in the store, with the key it is stored under. */
    private suspend fun allRecords(): List<Entry> =
        dataStore.data
            .catchDataStoreIoError()
            .first()
            .let { entriesOf(it) }

    /** Every entry in [prefs], with the key it is stored under. */
    private fun entriesOf(prefs: Preferences): List<Entry> =
        prefs
            .asMap()
            .filterKeys { codec.isEntryKey(it) }
            .mapNotNull { (key, value) ->
                val raw = value as? String ?: return@mapNotNull null
                val record = codec.decode(raw) ?: return@mapNotNull null
                Entry(codec.urlKeyOf(key), record)
            }

    /**
     * Deletes a picture that nobody points at any more.
     *
     * Best effort, and the failure is written down rather than dropped: a file that
     * could not be deleted stays on disk as an orphan, and the next sweep will try
     * again. What it must never do is fail the write that made it an orphan — the
     * metadata is already correct, and a picture nobody points at is not a broken
     * cache.
     */
    private suspend fun deleteImage(imageId: String) {
        runCatchingCancellable { images.delete(imageId) }
            .onFailure { failure ->
                log.w(failure) { "A preview image could not be deleted; it stays until the next sweep" }
            }
    }

    /**
     * The order entries are evicted in: least recently used first.
     *
     * The tie is broken by the key, so two entries used at the same moment leave in
     * the same order every time — a cache that evicts in a different order each run
     * is a cache nobody can test.
     */
    private fun lastUsedOrder(now: Long): Comparator<Entry> =
        compareBy<Entry> { effectiveLastUsed(it.record.lastAccessedAt, now) }
            .thenBy { it.key }

    /**
     * When the entry was last used, as far as the clock can be trusted.
     *
     * A stamp from the future — the clock has gone backwards since it was written —
     * is read as "now", because a future stamp is not evidence of recent use, and an
     * entry that claims to have been used later than the clock believes must not be
     * kept for ever on that claim.
     */
    private fun effectiveLastUsed(
        stamp: Long,
        now: Long,
    ): Long = minOf(stamp, now)

    companion object {
        /** How long an entry is trusted before it is refreshed in the background. */
        const val REFRESH_AFTER_MILLIS: Long = 6 * 60 * 60 * 1000L

        /**
         * How long an entry nobody has used may stay.
         *
         * A month, and a policy of its own: the six-hour threshold above says when
         * to fetch a page again, and this says when to forget one. A preview nobody
         * has opened in a month is not something anybody is going to open.
         */
        const val MAX_RETENTION_MILLIS: Long = 30 * 24 * 60 * 60 * 1000L

        /** How many bytes of image a preview accepts. A card is a few hundred px wide. */
        const val MAX_IMAGE_BYTES: Int = 512 * 1024

        /**
         * How many bytes the cached pictures may take together.
         *
         * The count bound and the per-picture bound do not make a disk bound between
         * them: five hundred pictures of half a megabyte are a quarter of a gigabyte.
         * So the pictures have a budget of their own, and the oldest go first.
         */
        const val MAX_IMAGE_TOTAL_BYTES: Long = 64L * 1024 * 1024

        /** How many bytes of HTML are read before parsing metadata out of it. */
        const val MAX_PAGE_BYTES: Int = 512 * 1024

        /**
         * How many addresses the cache keeps.
         *
         * Far more than a person keeps in titles, and small enough that a store never
         * meant to hold a table cannot grow into one.
         */
        const val MAX_ENTRIES: Int = 500

        /**
         * How long a use counts for.
         *
         * A preview looked at again a minute later has not become more used than it
         * was, so the stamp is not written again straight away: the store is not
         * written for every recomposition that shows the card.
         */
        const val ACCESS_COALESCE_MILLIS: Long = 5 * 60 * 1000L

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

/** A name for a picture file that no other picture shares. */
private fun randomImageId(): String {
    val stamp = Random.nextLong().toULong().toString(16)
    val counter = Random.nextInt().toUInt().toString(16)
    return "$stamp-$counter"
}
