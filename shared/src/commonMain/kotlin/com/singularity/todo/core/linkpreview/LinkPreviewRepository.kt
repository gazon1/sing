package com.singularity.todo.core.linkpreview

import co.touchlab.kermit.Logger
import com.singularity.todo.core.error.runCatchingCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private const val MAX_CONCURRENT_PREVIEW_REFRESHES = 4

/**
 * What the screen reads: the preview state of one address, and the way to dismiss it.
 *
 * A repository rather than a use case because there is nothing to decide and nothing
 * to write to the domain: the value is derived, cached and disposable, and no task,
 * project or note is touched by anything here.
 */
interface LinkPreviewRepository {
    /**
     * The preview of [url], as the cache holds it.
     *
     * Reads the cache and never fetches. Reading is what a recomposition and a
     * navigation do, and both must be free.
     */
    fun observe(url: String?): Flow<LinkPreviewState>

    /**
     * Produces the preview of [url], fetching the page when the cache has nothing
     * recent.
     *
     * Safe to call on every opening: a fresh page is read from the cache, and a cover
     * still pending can resume. A failure keeps whatever the cache already held.
     */
    suspend fun refresh(url: String): LinkPreviewState

    /** Dismisses the preview of [url] until the user asks for it again. */
    suspend fun hide(url: String)

    /**
     * Records that the preview of [url] was shown.
     *
     * The cache evicts by use, so a use has to be recorded somewhere — and it has to
     * be recorded where a preview is *shown*, not where it is observed: an observer
     * that never shows anything would keep every entry alive.
     *
     * The record is bookkeeping, not the card: a failure to write it must not
     * affect the preview and must not stop the observation that produced it. The
     * implementation therefore reports such a failure and carries on.
     */
    suspend fun markUsed(url: String)
}

/**
 * The one implementation, over [PageSource] and [LinkPreviewCache].
 *
 * ## Where the fetching happens
 *
 * On [dispatcher], never on the caller's. A preview is started from a ViewModel, and
 * decoding a page on the main thread would be a frozen frame for a card the user did
 * not ask for.
 *
 * ## What a failure means
 *
 * A page that cannot be read is [LinkPreviewState.Unavailable] — not an error the
 * screen reports, and not a state that removes the address from the text. Whatever
 * the cache already held for that address is kept, so a site that is briefly down
 * degrades to the card from earlier rather than to nothing.
 *
 * ## The image is not a requirement
 *
 * The metadata is stored before the image is fetched, and an image failure is
 * swallowed: a card with a title and no picture is a working card. The image bytes
 * land beside the entry on disk, because they are the one part not re-derivable.
 */
class LinkPreviewRepositoryImpl(
    private val source: PageSource,
    private val cache: LinkPreviewCache,
    /** Whether the user has left link previews on; see `Tasks.linkPreviewsEnabled`. */
    private val linkPreviewsEnabled: Flow<Boolean>,
    private val clock: kotlin.time.Clock,
    private val dispatcher: CoroutineDispatcher,
) : LinkPreviewRepository {
    private val log: Logger = Logger.withTag("LinkPreviewRepository")

    /**
     * Whether the store and the files have been brought into agreement yet.
     *
     * The work is done once: it is a sweep of the whole store, and a sweep on every
     * opening would cost more than the cache is worth.
     *
     * It is set **after** the sweep, not before it: a sweep that failed — a disk that
     * was busy, a store that was momentarily unreachable — has not brought anything
     * into agreement, and a flag that says it has would leave the cache unreconciled
     * until the process restarts.
     */
    private var reconciled = false

    /**
     * The reconciliation attempt in flight, if there is one.
     *
     * Concurrent callers share one attempt rather than queueing a series of them:
     * two openings at once must not turn into two sweeps of the whole store.
     */
    private var reconciliation: CompletableDeferred<Unit>? = null

    /**
     * Guards [reconciliation] and [reconciled].
     *
     * A lock of its own, and not the single-flight lock above: the reconciliation is
     * file work, and holding the network's lock across it would keep the fetch of an
     * unrelated address waiting for a disk.
     */
    private val reconciliationLock = Mutex()

    override fun observe(url: String?): Flow<LinkPreviewState> {
        if (url == null) return flowOf(LinkPreviewState.None)
        val key = PreviewUrls.keyOf(url)
        return combine(
            linkPreviewsEnabled,
            cache.observeHidden(key),
            cache.observeReady(key).flowOn(dispatcher),
        ) { on, hidden, preview ->
            when {
                !on -> LinkPreviewState.None
                hidden -> LinkPreviewState.Hidden
                preview != null -> preview
                else -> LinkPreviewState.Loading
            }
        }.distinctUntilChanged()
    }

    override suspend fun refresh(url: String): LinkPreviewState {
        val key = PreviewUrls.keyOf(url)
        val state = suppressedState(key) ?: fetchOnce(url, key)
        // The files are brought back into agreement with the store *after* the
        // answer, not before it: a store that is slow to answer must not hold up
        // the card the user is waiting for, and the sweep is work nobody is
        // waiting for.
        reconcileOnce()
        return state
    }

    /**
     * Brings the stored entries and the files on disk back into agreement, once.
     *
     * A picture can be written and never published, and a picture can be published
     * and never deleted — both leave a file nobody points at. The sweep that removes
     * them runs when the cache is first used, and the age sweep that forgets entries
     * nobody has come back to runs with it.
     */
    private suspend fun reconcileOnce() {
        val (attempt, isOwner) =
            reconciliationLock.withLock {
                if (reconciled) {
                    // Nothing to do: the store and the files already agree.
                    null to false
                } else {
                    val running = reconciliation
                    if (running != null && !running.isCompleted) {
                        running to false
                    } else {
                        CompletableDeferred<Unit>().also { reconciliation = it } to true
                    }
                }
            }
        if (attempt == null) return
        if (!isOwner) {
            // Somebody else is sweeping. Waiting for their answer is sharing the
            // attempt; sweeping again would be a second sweep of the whole store.
            attempt.await()
            return
        }
        try {
            val outcome = runCatchingCancellable { cache.reconcile() }
            if (outcome.isSuccess) {
                reconciliationLock.withLock { reconciled = true }
            } else {
                outcome.exceptionOrNull()?.let { failure ->
                    log.w(failure) { "The preview cache could not be brought into agreement with the files on disk" }
                }
            }
        } finally {
            // The waiters are released on every path, a cancellation included: a
            // caller that waits for an attempt that died waits for ever otherwise.
            attempt.complete(Unit)
        }
    }

    /**
     * Fetches [url] once, or waits for the fetch already running for it.
     *
     * One fetch per address at a time. Two surfaces showing the same task — two stacked
     * nav entries, a screen that reopens while the first is still loading — would
     * otherwise fetch the same page twice for the same answer.
     */
    private suspend fun fetchOnce(
        url: String,
        key: String,
    ): LinkPreviewState {
        val (flight, isOwner) =
            mutex.withLock {
                val existing = inFlight[key]
                if (existing != null) {
                    existing to false
                } else {
                    CompletableDeferred<LinkPreviewState>().also { inFlight[key] = it } to true
                }
            }
        if (!isOwner) {
            // The owner's coroutine holds the fetch, so a caller that gives up cancels
            // only its own `await` and leaves the answer coming for the others. If the
            // *owner* is cancelled, the flight fails with [PreviewOwnerGone] — and this
            // caller, still alive, takes the work over rather than inheriting somebody
            // else's cancellation. `ensureActive` is what tells the two apart: this
            // coroutine's own cancellation is rethrown, the owner's is not.
            val waited = runCatchingCancellable { flight.await() }
            if (waited.isSuccess) return waited.getOrThrow()
            coroutineContext.ensureActive()
            return fetchOnce(url, key)
        }
        try {
            val state =
                withContext(dispatcher) {
                    runCatchingCancellable { refreshAsOwner(url, key) }
                        .getOrElse {
                            cache.ready(key) ?: LinkPreviewState.Unavailable
                        }
                }
            // A toggle or dismissal can arrive during a refresh of an existing card.
            val settled = suppressedState(key) ?: state
            flight.complete(settled)
            return settled
        } finally {
            // Ends the flight for the waiters on **every** path, cancellation included.
            // The entry leaves the map *first*: a waiter woken by the owner's death must
            // find no flight and take the work over, not join a dead one and spin.
            // `NonCancellable`, because the owner is usually on its way out when this
            // runs — a cancelled coroutine must still be able to close the flight, or
            // the entry stays in the map for the next caller to wait on forever.
            withContext(NonCancellable) { mutex.withLock { inFlight.remove(key, flight) } }
            // The waiters are told the owner is gone rather than left to inherit its
            // cancellation: a live waiter takes the work over, and `ensureActive` in
            // the waiter still rethrows *its own* cancellation. Skipped when the flight
            // already carries an answer — a completed deferred ignores the failure.
            if (!flight.isCompleted) {
                flight.completeExceptionally(PreviewOwnerGone())
            }
        }
    }

    /** The fetch already running per address, so a second caller waits rather than repeats. */
    private val inFlight = mutableMapOf<String, CompletableDeferred<LinkPreviewState>>()

    /** Guards [inFlight], which more than one coroutine reads and writes. */
    private val mutex = Mutex()
    private val refreshPermits = Semaphore(MAX_CONCURRENT_PREVIEW_REFRESHES)

    override suspend fun hide(url: String) {
        cache.hide(PreviewUrls.keyOf(url))
    }

    override suspend fun markUsed(url: String) {
        // The use is recorded where the card is published, and the publication is
        // already done by the time this runs. A store that cannot take the stamp
        // is a bookkeeping failure: it is written down, and the caller — the
        // collector that publishes the card — carries on. A cancellation is not a
        // bookkeeping failure and is not swallowed here.
        runCatchingCancellable { cache.markUsed(PreviewUrls.keyOf(url)) }
            .onFailure { failure ->
                log.w(failure) { "The use of the preview could not be recorded" }
            }
    }

    private suspend fun suppressedState(key: String): LinkPreviewState? =
        when {
            !linkPreviewsEnabled.first() -> LinkPreviewState.None
            cache.observeHidden(key).first() -> LinkPreviewState.Hidden
            else -> null
        }

    private suspend fun refreshAsOwner(
        url: String,
        key: String,
    ): LinkPreviewState {
        if (cache.isFresh(key) && cache.pendingImageUrl(key) == null) {
            return cache.ready(key) ?: LinkPreviewState.Loading
        }
        // Only the elected owner waits for a permit. Its page and cover share that permit.
        return refreshPermits.withPermit {
            suppressedState(key) ?: fetchAndStore(url, key)
        }
    }

    /**
     * Fetches [url], reads its metadata, stores it, and answers with it.
     *
     * The image is fetched after the entry is stored and its failure is dropped on
     * purpose: the picture is optional, the page's title is the card.
     */
    private suspend fun fetchAndStore(
        url: String,
        key: String,
    ): LinkPreviewState {
        val fetched = if (cache.isFresh(key)) null else fetchPage(url)
        val image = if (fetched == null) cache.pendingImageUrl(key) else fetched.imageUrl
        if (image != null && suppressedState(key) == null) {
            coroutineContext.ensureActive()
            runCatchingCancellable { storeImage(key, image) }
                .onFailure { cache.discardPendingImage(key, image) }
        }
        return cache.ready(key) ?: fetched?.let(LinkPreviewState::Ready) ?: LinkPreviewState.Loading
    }

    private suspend fun fetchPage(url: String): LinkPreview {
        val page = source.fetch(url, LinkPreviewCache.MAX_PAGE_BYTES, FetchKind.Html)
        val metadata = PageMetadataParser.parse(page.bytes.decodeToString(), page.finalUrl)
        val preview =
            LinkPreview(
                url = url,
                siteName = metadata.siteName,
                title = metadata.title.orEmpty(),
                description = metadata.description,
                imageUrl = metadata.imageUrl,
                fetchedAt = clock.now().toEpochMilliseconds(),
            )
        cache.put(preview)
        return preview
    }

    /**
     * Downloads [imageUrl] through the same guarded path as the page itself.
     *
     * It is not handed to the image loader as a remote address: the address came from
     * the page, and letting the loader request it directly would skip the SSRF check,
     * the size limit and the media-type check that the page went through.
     */
    private suspend fun storeImage(
        key: String,
        imageUrl: String,
    ) {
        val image = source.fetch(imageUrl, LinkPreviewCache.MAX_IMAGE_BYTES, FetchKind.Image)
        coroutineContext.ensureActive()
        cache.putImage(key, imageUrl, image.bytes)
    }
}

/**
 * Thrown into the waiters of a flight whose owner died.
 *
 * Deliberately **not** a [kotlinx.coroutines.CancellationException]: a waiter that is
 * still alive has to be able to tell the owner's death from its own cancellation, and
 * only the second one may end the waiter's coroutine. Signalling the owner's death
 * with a cancellation — which is what cancelling the flight did — made every waiter
 * inherit a cancellation nobody asked for, and the card never appeared.
 */
private class PreviewOwnerGone : RuntimeException("the fetch owner was cancelled")
