package com.singularity.todo.core.linkpreview

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The preview of the address a piece of text names, kept alive by whoever shows it.
 *
 * ## What it is for
 *
 * Two surfaces show a link preview — a task and (later) a note — and both want the
 * same three things: the preview of the address the text names, a way to fetch it
 * again, and a way to dismiss it. This is those three things and nothing else. The
 * **text** is not its business: the caller says which address is current, and the
 * slot shows the preview of that address.
 *
 * ## What it reads
 *
 * [urls] is the address the text currently names, or null when it names none. The
 * slot observes the repository's cache for it and publishes what the cache holds.
 * Reading is free: the page is fetched by [refresh], not by the collection.
 *
 * ## Why a late answer is dropped
 *
 * The text may name another address while the page is in flight. The card describes
 * *the address being observed*, so an answer for an address the slot no longer
 * observes must not be put on screen — the collector already shows the newer one.
 * [refresh] therefore compares the address it was asked for with [currentUrl] — the
 * address the text names **now** — and drops the answer when they differ.
 *
 * The comparison uses [currentUrl] and not the address the collector saw last: the
 * collector runs one step behind the source, so its last address can still be the old
 * one at the moment a late answer arrives.
 *
 * ## Who owns the work
 *
 * [scope] owns the collection and the current refresh. A source change cancels
 * this slot's refresh if its normalized address is obsolete. Other callers can
 * keep the same address alive through the repository.
 *
 * @param previews the repository, which owns the cache and the guarded fetch.
 * @param scope the scope that owns the collection and the fetch.
 * @param urls the address the text names, or null when it names none.
 * @param currentUrl the address the text names right now — the same source as [urls],
 * read synchronously.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinkPreviewSlot(
    private val previews: LinkPreviewRepository,
    private val scope: CoroutineScope,
    urls: Flow<String?>,
    private val currentUrl: () -> String?,
) {
    private data class Refresh(val key: String, val job: Job)

    private val _state = MutableStateFlow<LinkPreviewState>(LinkPreviewState.None)

    /**
     * Completes when the first observation has been handled.
     *
     * A refresh may sweep the entries the cache holds, and a sweep forgets an entry
     * nobody has used for longer than the retention age. The use that keeps an entry
     * alive is written by the collector, one line after the card is published — so a
     * refresh that runs between the two would sweep the very entry whose card is on
     * screen, and the card would be left with nothing in the cache.
     *
     * The gate is local to this slot and lasts for one observation: after the first
     * card has been handled, a refresh is free again — a refresh is not a use, and it
     * must not keep the entry alive on its own.
     */
    private val firstObservationHandled = CompletableDeferred<Unit>()

    // Slot owners can run on different threads. Keep the validity check and the
    // publication together so an obsolete result cannot overwrite a newer card.
    private val slotState = Mutex()
    private var activeRefresh: Refresh? = null

    /** What the screen shows for the address being observed. */
    val state: StateFlow<LinkPreviewState> = _state.asStateFlow()

    /**
     * The card follows the address the text names.
     *
     * Started as a field, not from an `init` block: a coroutine launched from `init` can
     * observe the object before it is finished, and the rule that forbids it is the one
     * this field exists to satisfy.
     */
    @Suppress("UnusedPrivateProperty") // the handle is never read: the field exists to host the launch
    private val collector =
        scope.launch {
            urls
                .distinctUntilChanged()
                .onEach { cancelObsoleteRefresh() }
                .flatMapLatest { url ->
                    val key = url?.let(PreviewUrls::keyOf)
                    previews.observe(url).map { key to it }
                }.collect { (key, state) ->
                    val shown =
                        slotState.withLock {
                            if (isCurrent(key)) {
                                _state.value = state
                                true
                            } else {
                                false
                            }
                        }
                    // A preview that is on screen is a preview that was used, and the
                    // cache evicts by use. The mark is written where the card is
                    // published — not where it is observed — so an observer that
                    // shows nothing keeps nothing alive.
                    try {
                        if (shown && state is LinkPreviewState.Ready) {
                            previews.markUsed(state.preview.url)
                        }
                    } finally {
                        // The observation is handled once the use it implies has been
                        // written — or once it turned out to imply none.
                        firstObservationHandled.complete(Unit)
                    }
                }
        }

    /**
     * Fetches [url] and shows the answer — unless the text has named another address
     * while the page was in flight.
     */
    fun refresh(url: String) {
        val key = PreviewUrls.keyOf(url)
        scope.launch {
            // The first card is handled before the refresh runs. A refresh that swept
            // the cache first would forget an entry the user is looking at, because
            // the use that keeps it alive is written by the collector.
            firstObservationHandled.await()
            val job = coroutineContext.job
            slotState.withLock {
                val previous = activeRefresh
                if (!isCurrent(key) || (previous?.key == key && previous.job.isActive)) return@launch
                activeRefresh = Refresh(key, job)
                previous?.job?.cancel()
            }
            ensureActive()
            val refreshed = previews.refresh(url)
            slotState.withLock {
                ensureActive()
                if (activeRefresh?.job === job) {
                    if (isCurrent(key)) _state.value = refreshed
                    activeRefresh = null
                }
            }
        }
    }

    private fun isCurrent(key: String?): Boolean = currentUrl()?.let(PreviewUrls::keyOf) == key

    private suspend fun cancelObsoleteRefresh() =
        slotState.withLock {
            val request = activeRefresh ?: return@withLock
            if (!isCurrent(request.key)) {
                activeRefresh = null
                request.job.cancel()
            }
        }

    /**
     * Dismisses the preview that is on screen.
     *
     * Only a preview that is actually shown can be dismissed: the address is read from
     * the state rather than from a field the collector also writes, because a hide
     * that lands on the wrong address is a dismissal the user did not make.
     */
    fun hide() {
        val url = (_state.value as? LinkPreviewState.Ready)?.preview?.url ?: return
        scope.launch { previews.hide(url) }
    }
}
