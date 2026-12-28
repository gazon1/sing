package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the screen gets, and what the network is asked for.
 *
 * The page source is a fake, so the tests can say both "what came back" and "how many
 * times was it asked" — the second is the caching requirement, and it is the one a
 * recomposition would break silently.
 */
@Tag("fast")
class LinkPreviewRepositoryTest {
    private class MemoryPreferences(private val afterCommit: suspend () -> Unit = {}) : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            afterCommit()
            return next
        }
    }

    /** Answers pages from a map, counts the calls, and can be made to fail. */
    private class FakeSource(
        private val pages: Map<String, String> = emptyMap(),
        private val images: Map<String, ByteArray> = emptyMap(),
        private val finalUrls: Map<String, String> = emptyMap(),
    ) : PageSource {
        val requested = mutableListOf<String>()
        var failWith: PreviewFetchException? = null

        /**
         * When an address has one here, its page fetch waits for it.
         *
         * The moment before the answer is the only way to see what the repository does
         * while a fetch is on the wire — a stale card still on screen, a second caller
         * joining, a third address waiting its turn.
         */
        val holds = mutableMapOf<String, CompletableDeferred<Unit>>()

        override suspend fun fetch(
            url: String,
            maxBytes: Int,
            kind: FetchKind,
        ): FetchedPage {
            requested += url
            holds[url]?.await()
            failWith?.let { throw it }
            val bytes =
                when (kind) {
                    FetchKind.Html -> pages[url]?.encodeToByteArray()
                    FetchKind.Image -> images[url]
                }
            if (bytes == null) throw PreviewFetchException("no ${kind.name.lowercase()} at $url")
            return FetchedPage(
                finalUrl = finalUrls[url] ?: url,
                bytes = bytes,
                contentType = if (kind == FetchKind.Html) "text/html" else "image/png",
            )
        }
    }

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-02-01T00:00:00Z"))
    private val url = "https://example.com/post"
    private val html =
        """
        <meta property="og:title" content="The page title">
        <meta property="og:description" content="The page description">
        <meta property="og:site_name" content="Example">
        <meta property="og:image" content="https://example.com/cover.png">
        """.trimIndent()

    private fun repository(
        source: PageSource,
        enabled: Boolean = true,
        cache: LinkPreviewCache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock),
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ) = LinkPreviewRepositoryImpl(
        source = source,
        cache = cache,
        linkPreviewsEnabled = MutableStateFlow(enabled),
        clock = clock,
        dispatcher = dispatcher,
    )

    @Test
    fun `the page's metadata becomes the preview`() =
        runTest {
            val state = repository(FakeSource(mapOf(url to html))).refresh(url)
            val ready = state as LinkPreviewState.Ready
            assertEquals("The page title", ready.preview.displayTitle)
            assertEquals("Example", ready.preview.siteName)
            assertEquals("The page description", ready.preview.description)
        }

    @Test
    fun `a second refresh within the window does not fetch again`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val repo = repository(source)
            repo.refresh(url)
            repo.refresh(url)
            assertEquals(1, source.requested.count { it == url }, "a fresh entry must not cost a request")
        }

    @Test
    fun `a refresh for the same key cannot replace metadata while its first cover is in flight`() =
        runTest {
            val firstImage = "https://example.com/cover.png"
            val nextImage = "https://example.com/next.png"
            val pages = mutableMapOf(url to html)
            val firstBytes = byteArrayOf(1)
            val nextBytes = byteArrayOf(2)
            val source = FakeSource(pages, mapOf(firstImage to firstBytes, nextImage to nextBytes))
            val firstGate = CompletableDeferred<Unit>().also { source.holds[firstImage] = it }
            val nextGate = CompletableDeferred<Unit>().also { source.holds[nextImage] = it }
            val files = FakePreviewImageStorage()
            val repo = repository(source, cache = LinkPreviewCache(MemoryPreferences(), files, clock))
            val first = async { repo.refresh(url) }
            runCurrent()

            clock.advance(kotlin.time.Duration.parse("7h"))
            pages[url] = html.replace("The page title", "Updated title").replace(firstImage, nextImage)
            val waiter = async { repo.refresh("$url#same-address") }
            runCurrent()
            assertEquals(listOf(url, firstImage), source.requested)
            assertEquals("The page title", (repo.observe(url).first() as LinkPreviewState.Ready).preview.title)

            firstGate.complete(Unit)
            val firstReady = first.await() as LinkPreviewState.Ready
            assertEquals(firstReady, waiter.await())
            assertContentEquals(firstBytes, files.bytesAt(assertNotNull(firstReady.image).path))

            val next = async { repo.refresh(url) }
            runCurrent()
            val beforeNextCover = repo.observe(url).first() as LinkPreviewState.Ready
            assertEquals("Updated title", beforeNextCover.preview.title)
            assertNull(beforeNextCover.image)
            nextGate.complete(Unit)
            val nextReady = next.await() as LinkPreviewState.Ready
            assertContentEquals(nextBytes, files.bytesAt(assertNotNull(nextReady.image).path))
            assertEquals(listOf(url, firstImage, url, nextImage), source.requested)
        }

    @Test
    fun `metadata appears before the image arrives through the guarded source`() =
        runTest {
            val imageUrl = "https://example.com/cover.png"
            val source = FakeSource(mapOf(url to html), mapOf(imageUrl to byteArrayOf(1, 2, 3)))
            val gate = CompletableDeferred<Unit>().also { source.holds[imageUrl] = it }
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            val repo = repository(source, cache = cache)
            val readyWithImage =
                async {
                    repo
                        .observe(url)
                        .filterIsInstance<LinkPreviewState.Ready>()
                        .first { it.image != null }
                }
            val refresh = async { repo.refresh(url) }
            runCurrent()

            val before = repo.observe(url).first() as LinkPreviewState.Ready
            assertEquals("The page title", before.preview.title)
            assertNull(before.image)
            assertEquals(listOf(url, imageUrl), source.requested)

            gate.complete(Unit)
            val after = readyWithImage.await()
            assertTrue(assertNotNull(after.image).path.endsWith(".img"))
            assertEquals(after, refresh.await())
        }

    @Test
    fun `reopening after cancellation retries the cover once without fetching the page again`() =
        runTest {
            val imageUrl = "https://example.com/cover.png"
            val source = FakeSource(mapOf(url to html), mapOf(imageUrl to byteArrayOf(1)))
            val gate = CompletableDeferred<Unit>().also { source.holds[imageUrl] = it }
            val repo = repository(source)
            val removed = async { repo.refresh(url) }
            runCurrent()
            assertEquals(listOf(url, imageUrl), source.requested)
            val metadata = repo.observe(url).first() as LinkPreviewState.Ready
            assertNull(metadata.image)
            removed.cancelAndJoin()

            val restored = async { repo.refresh("$url#restored") }
            val second = async { repo.refresh(url) }
            runCurrent()
            assertEquals(listOf(url, imageUrl, imageUrl), source.requested)
            gate.complete(Unit)

            val ready = restored.await() as LinkPreviewState.Ready
            assertEquals(metadata.preview, ready.preview)
            assertNotNull(ready.image)
            assertEquals(ready, second.await())
            assertEquals(ready, repo.refresh(url))
            assertEquals(listOf(url, imageUrl, imageUrl), source.requested)
        }

    @Test
    fun `cancellation during the metadata commit leaves the cover available for a later refresh`() =
        runTest {
            val imageUrl = "https://example.com/cover.png"
            val committed = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val preferences =
                MemoryPreferences {
                    committed.complete(Unit)
                    reply.await()
                }
            val cache = LinkPreviewCache(preferences, FakePreviewImageStorage(), clock)
            val source = FakeSource(mapOf(url to html), mapOf(imageUrl to byteArrayOf(1)))
            val repo = repository(source, cache = cache)
            val removed = async { repo.refresh(url) }
            committed.await()
            removed.cancel()
            reply.complete(Unit)
            removed.join()
            assertEquals(listOf(url), source.requested)

            val ready = repo.refresh(url) as LinkPreviewState.Ready
            assertEquals("The page title", ready.preview.title)
            assertNotNull(ready.image)
            assertEquals(listOf(url, imageUrl), source.requested)
        }

    @Test
    fun `a failed image does not cost the preview`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val repo = repository(source)
            val state = repo.refresh(url)
            assertTrue(state is LinkPreviewState.Ready, "a card without a picture is still a card")
            assertNull(state.image)
            assertEquals(state, repo.refresh(url))
            assertEquals(listOf(url, "https://example.com/cover.png"), source.requested)
        }

    @Test
    fun `a failed download for old metadata leaves the replacement cover pending`() =
        runTest {
            val oldImage = "https://example.com/cover.png"
            val nextImage = "https://example.com/new.png"
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            val source = FakeSource(mapOf(url to html), mapOf(nextImage to byteArrayOf(2)))
            source.holds[oldImage] = CompletableDeferred()
            val repo = repository(source, cache = cache)
            val oldRefresh = async { repo.refresh(url) }
            runCurrent()

            val old = (repo.observe(url).first() as LinkPreviewState.Ready).preview
            cache.put(old.copy(title = "New title", imageUrl = nextImage))
            source.holds.getValue(oldImage).complete(Unit)
            assertNull((oldRefresh.await() as LinkPreviewState.Ready).image)
            val ready = repo.refresh(url) as LinkPreviewState.Ready
            assertEquals("New title", ready.preview.title)
            assertNotNull(ready.image)
            assertEquals(listOf(url, oldImage, nextImage), source.requested)
        }

    @Test
    fun `the image uses the redirected document base and the entry keeps the requested address`() =
        runTest {
            val image = "https://redirect.example.com/served/images/cover.png"
            val source =
                FakeSource(
                    pages =
                        mapOf(
                            url to
                                """
                                <base href="images/"><link rel="canonical" href="https://canonical.example.com/post">
                                <title>The page</title><meta name="twitter:image:src" content="cover.png">
                                """.trimIndent(),
                        ),
                    images = mapOf(image to byteArrayOf(1)),
                    finalUrls = mapOf(url to "https://redirect.example.com/served/index.html"),
                )
            val repo = repository(source)
            val state = repo.refresh(url) as LinkPreviewState.Ready

            assertEquals(listOf(url, image), source.requested)
            assertEquals(url, state.preview.url)
            assertEquals(image, state.preview.imageUrl)
            assertNotNull(state.image)
            assertEquals(state, repo.observe(url).first())
        }

    @Test
    fun `a failed fetch is unavailable and the address stays in the title's hands`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            source.failWith = PreviewFetchException("offline")
            assertEquals(LinkPreviewState.Unavailable, repository(source).refresh(url))
        }

    @Test
    fun `a failed refetch keeps the preview that was already there`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            val repo = repository(source, cache = cache)
            repo.refresh(url)

            // Six hours later the entry is stale; the site is now unreachable.
            clock.advance(kotlin.time.Duration.parse("7h"))
            source.failWith = PreviewFetchException("offline")

            val state = repo.refresh(url) as LinkPreviewState.Ready
            assertEquals("The page title", state.preview.title)
        }

    @Test
    fun `the toggle off means nothing is fetched at all`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val repo = repository(source, enabled = false)
            assertEquals(LinkPreviewState.None, repo.refresh(url))
            assertTrue(source.requested.isEmpty(), "the toggle is read before the request, not after")
        }

    @Test
    fun `the toggle off makes an observation report nothing`() =
        runTest {
            val repo = repository(FakeSource(mapOf(url to html)), enabled = false)
            assertEquals(LinkPreviewState.None, repo.observe(url).first())
        }

    @Test
    fun `a hidden preview is hidden and not refetched`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val repo = repository(source)
            repo.hide(url)
            assertEquals(LinkPreviewState.Hidden, repo.refresh(url))
            assertTrue(source.requested.isEmpty())
        }

    @Test
    fun `a title without an address observes nothing`() =
        runTest {
            assertEquals(LinkPreviewState.None, repository(FakeSource()).observe(null).first())
        }

    @Test
    fun `a page with no metadata still yields a preview titled by its host`() =
        runTest {
            val state = repository(FakeSource(mapOf(url to "<html></html>"))).refresh(url)
            val ready = state as LinkPreviewState.Ready
            assertEquals("example.com", ready.preview.displayTitle)
        }

    @Test
    fun `the source is asked for html, and a page failure surfaces as a failed fetch`() =
        runTest {
            val source = FakeSource()
            assertFailsWith<PreviewFetchException> { source.fetch(url, 1024, FetchKind.Html) }
        }

    @Test
    fun `two callers for the same address cost one fetch`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            // Both are started before either can finish: the second must wait for the
            // first, not fetch the page a second time. A `StandardTestDispatcher` keeps
            // them suspended until the scheduler runs them together — `Unconfined` would
            // finish the first before the second existed, and prove nothing.
            val gate = CompletableDeferred<Unit>()
            var pageFetches = 0
            val slow =
                object : PageSource {
                    override suspend fun fetch(
                        url: String,
                        maxBytes: Int,
                        kind: FetchKind,
                    ): FetchedPage {
                        // Count the page only: the picture is a second, legitimate fetch of
                        // a different address, and counting it would hide the bug this test
                        // is about.
                        if (kind == FetchKind.Html) {
                            pageFetches++
                            gate.await()
                        }
                        return source.fetch(url, maxBytes, kind)
                    }
                }
            val repo = repository(slow, dispatcher = StandardTestDispatcher(testScheduler))
            // The test body and the repository share one scheduler, so `runCurrent`
            // advances both and the two callers really are in flight together.
            val first = async { repo.refresh(url) }
            runCurrent()
            val second = async { repo.refresh(url) }
            runCurrent()
            gate.complete(Unit)
            first.await()
            second.await()
            assertEquals(1, pageFetches, "the second caller must join the first fetch, not repeat it")
        }

    @Test
    fun `different addresses are fetched independently`() =
        runTest {
            val other = "https://example.org/other"
            val source = FakeSource(mapOf(url to html, other to html))
            val repo = repository(source)
            val a = async { repo.refresh(url) }
            val b = async { repo.refresh(other) }
            a.await()
            b.await()
            assertEquals(
                listOf(url, other).sorted(),
                source.requested.filter { it != "https://example.com/cover.png" }.sorted(),
            )
        }

    @Test
    fun `a result that lands after the setting is turned off is not shown`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val enabled = MutableStateFlow(true)
            val gate = CompletableDeferred<Unit>()
            val slow =
                object : PageSource {
                    override suspend fun fetch(
                        url: String,
                        maxBytes: Int,
                        kind: FetchKind,
                    ): FetchedPage {
                        if (kind == FetchKind.Html) gate.await()
                        return source.fetch(url, maxBytes, kind)
                    }
                }
            val repo =
                LinkPreviewRepositoryImpl(
                    source = slow,
                    cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock),
                    linkPreviewsEnabled = enabled,
                    clock = clock,
                    dispatcher = StandardTestDispatcher(testScheduler),
                )
            val inFlight = async { repo.refresh(url) }
            runCurrent()
            // The user turns the feature off while the page is on the wire.
            enabled.value = false
            gate.complete(Unit)
            // The answer may still be cached — a later opt-in should find it — but it must
            // not be handed back as something to put on screen.
            assertEquals(LinkPreviewState.None, inFlight.await())
            assertEquals(LinkPreviewState.None, repo.observe(url).first())
            assertEquals(listOf(url), source.requested)
        }

    @Test
    fun `a fifth address waits until a running page and its cover finish`() =
        runTest {
            val addresses = (1..5).map { "$url/$it" }
            val cover = "https://example.com/cover.png"
            val pages = addresses.associateWith { "<title>A page</title>" } + (addresses.first() to html)
            val source = FakeSource(pages, mapOf(cover to byteArrayOf(1)))
            val gates = (addresses.take(4) + cover).associateWith { CompletableDeferred<Unit>() }
            source.holds.putAll(gates)
            val repo = repository(source)
            val refreshes = addresses.map { address -> async { repo.refresh(address) } }
            runCurrent()
            assertEquals(addresses.take(4), source.requested)

            gates.getValue(addresses.first()).complete(Unit)
            runCurrent()
            assertEquals(addresses.take(4) + cover, source.requested)
            assertNull((repo.observe(addresses.first()).first() as LinkPreviewState.Ready).image)

            gates.getValue(cover).complete(Unit)
            runCurrent()
            assertEquals(addresses.take(4) + cover + addresses.last(), source.requested)
            assertNotNull((refreshes.first().await() as LinkPreviewState.Ready).image)
            assertTrue(refreshes.last().await() is LinkPreviewState.Ready)
            gates.values.forEach { it.complete(Unit) }
            refreshes.forEach { assertTrue(it.await() is LinkPreviewState.Ready) }
        }

    @Test
    fun `a failed page frees its permit for a live waiter and skips cancelled queued work`() =
        runTest {
            val occupied = (1..4).map { "$url/$it" }
            val abandoned = "$url/abandoned"
            val shared = "$url/shared"
            val spelling = "$shared#same-key"
            val source = FakeSource((occupied.drop(1) + spelling).associateWith { "<title>A page</title>" })
            val gates = occupied.associateWith { CompletableDeferred<Unit>() }
            source.holds.putAll(gates)
            val repo = repository(source)
            val running = occupied.map { address -> async { repo.refresh(address) } }
            runCurrent()
            val cancelled = async { repo.refresh(abandoned) }
            val owner = async { repo.refresh(shared) }
            runCurrent()
            val waiter = async { repo.refresh(spelling) }
            runCurrent()
            cancelled.cancelAndJoin()
            owner.cancelAndJoin()
            runCurrent()
            assertEquals(occupied, source.requested)

            gates.getValue(occupied.first()).complete(Unit)
            assertEquals(LinkPreviewState.Unavailable, running.first().await())
            assertTrue(waiter.await() is LinkPreviewState.Ready)
            assertEquals(occupied + spelling, source.requested)
            gates.values.forEach { it.complete(Unit) }
            running.drop(1).forEach { assertTrue(it.await() is LinkPreviewState.Ready) }
        }

    @Test
    fun `a slot changing its address leaves the permit queue and its replacement can fetch`() =
        runTest {
            val occupied = (1..4).map { "$url/$it" }
            val obsolete = "$url/obsolete"
            val next = "$url/next"
            val source = FakeSource((occupied + next).associateWith { "<title>A page</title>" })
            val gates = occupied.associateWith { CompletableDeferred<Unit>() }
            source.holds.putAll(gates)
            val repo = repository(source)
            val running = occupied.map { address -> async { repo.refresh(address) } }
            val urls = MutableStateFlow<String?>(obsolete)
            val slot = LinkPreviewSlot(repo, backgroundScope, urls) { urls.value }
            slot.refresh(obsolete)
            runCurrent()
            assertEquals(occupied, source.requested)

            urls.value = next
            runCurrent()
            gates.getValue(occupied.first()).complete(Unit)
            running.first().await()
            runCurrent()
            assertEquals(occupied, source.requested)

            slot.refresh(next)
            runCurrent()
            assertEquals(occupied + next, source.requested)
            assertEquals(next, (slot.state.value as LinkPreviewState.Ready).preview.url)
            gates.values.forEach { it.complete(Unit) }
            running.forEach { it.await() }
        }

    @Test
    fun `when a slot leaves a live slot for the same normalized address receives the preview`() =
        runTest {
            val spelling = "$url#same-key"
            val source = FakeSource(mapOf(url to "<title>First</title>", spelling to "<title>Shared page</title>"))
            source.holds[url] = CompletableDeferred()
            val repo = repository(source)
            val firstUrl = MutableStateFlow<String?>(url)
            val first = LinkPreviewSlot(repo, backgroundScope, firstUrl) { firstUrl.value }
            val second = LinkPreviewSlot(repo, backgroundScope, flowOf(spelling)) { spelling }
            first.refresh(url)
            runCurrent()
            second.refresh(spelling)
            runCurrent()
            assertEquals(listOf(url), source.requested)

            firstUrl.value = null
            runCurrent()
            assertEquals(listOf(url, spelling), source.requested)
            assertEquals("Shared page", (second.state.value as LinkPreviewState.Ready).preview.title)
            assertEquals(LinkPreviewState.None, first.state.value)
        }

    @Test
    fun `an owner that is cancelled does not leave its waiters hanging`() =
        runTest {
            // A waiter must not outlive the fetch it is waiting on. If the owner is
            // cancelled mid-flight and its deferred is never completed, every waiter
            // hangs for the life of its scope — a leak that looks like a slow screen.
            val source = FakeSource(mapOf(url to html))
            val gate = CompletableDeferred<Unit>()
            val slow =
                object : PageSource {
                    override suspend fun fetch(
                        url: String,
                        maxBytes: Int,
                        kind: FetchKind,
                    ): FetchedPage {
                        if (kind == FetchKind.Html) gate.await()
                        return source.fetch(url, maxBytes, kind)
                    }
                }
            val repo = repository(slow, dispatcher = StandardTestDispatcher(testScheduler))
            val owner = async { repo.refresh(url) }
            runCurrent()
            val waiter = async { repo.refresh(url) }
            runCurrent()

            owner.cancel()
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            // The waiter must get an answer — a cancellation is an answer too — rather
            // than waiting forever for an owner that is gone.
            assertTrue(waiter.isCompleted, "a waiter must not outlive the owner that was cancelled")
            runCatching { waiter.await() }
        }

    @Test
    fun `a waiter that gives up does not cancel the owner's fetch`() =
        runTest {
            val source = FakeSource(mapOf(url to html))
            val gate = CompletableDeferred<Unit>()
            var pageFetches = 0
            val slow =
                object : PageSource {
                    override suspend fun fetch(
                        url: String,
                        maxBytes: Int,
                        kind: FetchKind,
                    ): FetchedPage {
                        if (kind == FetchKind.Html) {
                            pageFetches++
                            gate.await()
                        }
                        return source.fetch(url, maxBytes, kind)
                    }
                }
            val repo = repository(slow, dispatcher = StandardTestDispatcher(testScheduler))
            val owner = async { repo.refresh(url) }
            runCurrent()
            val waiter = async { repo.refresh(url) }
            runCurrent()

            waiter.cancel()
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            assertTrue(owner.await() is LinkPreviewState.Ready)
            assertEquals(1, pageFetches, "the owner's fetch must survive a waiter giving up")
        }

    @Test
    fun `a live waiter takes the fetch over when the owner is cancelled`() =
        runTest {
            // The owner is the coroutine that holds the fetch. When it dies — a screen
            // closed mid-request, a scope torn down — the waiters are still there, and
            // the one answer they need is the one nobody is fetching any more. A waiter
            // that inherits the owner's cancellation answers nothing at all, and the
            // card never appears.
            val source = FakeSource(mapOf(url to html))
            val gate = CompletableDeferred<Unit>()
            source.holds[url] = gate
            val repo = repository(source, dispatcher = StandardTestDispatcher(testScheduler))
            val owner = async { repo.refresh(url) }
            runCurrent()
            val waiter = async { repo.refresh(url) }
            runCurrent()

            owner.cancel()
            runCurrent()

            // The owner is gone and the waiter is alive: the work is the waiter's now.
            gate.complete(Unit)
            runCurrent()

            assertTrue(
                waiter.await() is LinkPreviewState.Ready,
                "a live waiter must take the fetch over rather than inherit the owner's cancellation",
            )
        }

    @Test
    fun `a refresh after every caller gave up starts a new fetch`() =
        runTest {
            // Both callers are gone, so nobody is waiting for an answer any more. The
            // in-flight entry must not survive them: a leftover entry is a flight whose
            // owner is dead, and the next caller would wait on it forever.
            val source = FakeSource(mapOf(url to html))
            val gate = CompletableDeferred<Unit>()
            source.holds[url] = gate
            val repo = repository(source, dispatcher = StandardTestDispatcher(testScheduler))
            val owner = async { repo.refresh(url) }
            runCurrent()
            val waiter = async { repo.refresh(url) }
            runCurrent()

            owner.cancel()
            waiter.cancel()
            runCurrent()

            gate.complete(Unit)
            val later = async { repo.refresh(url) }
            runCurrent()

            assertTrue(
                later.await() is LinkPreviewState.Ready,
                "a dead flight must not be left behind for the next caller to wait on",
            )
        }

    @Test
    fun `two addresses are on the wire at the same time`() =
        runTest {
            // One address must not queue behind another. The lock that guards the
            // in-flight map may be held while the map is read, but never while a page
            // is being fetched — a global lock over the I/O would make every preview
            // wait for every other one.
            val other = "https://example.org/other"
            val source = FakeSource(mapOf(url to html, other to html))
            val gates = mapOf(url to CompletableDeferred<Unit>(), other to CompletableDeferred<Unit>())
            var onTheWire = 0
            var peak = 0
            val slow =
                object : PageSource {
                    override suspend fun fetch(
                        url: String,
                        maxBytes: Int,
                        kind: FetchKind,
                    ): FetchedPage {
                        if (kind == FetchKind.Html) {
                            onTheWire++
                            peak = maxOf(peak, onTheWire)
                            gates.getValue(url).await()
                            onTheWire--
                        }
                        return source.fetch(url, maxBytes, kind)
                    }
                }
            val repo = repository(slow, dispatcher = StandardTestDispatcher(testScheduler))
            val first = async { repo.refresh(url) }
            val second = async { repo.refresh(other) }
            runCurrent()

            assertEquals(2, peak, "a second address must not wait for the first one's page")

            gates.getValue(url).complete(Unit)
            gates.getValue(other).complete(Unit)
            runCurrent()
            assertTrue(first.await() is LinkPreviewState.Ready)
            assertTrue(second.await() is LinkPreviewState.Ready)
        }

    @Test
    fun `a failed fetch can be tried again`() =
        runTest {
            // A page that could not be read is not a cached answer, so the next attempt
            // has to reach the network again. A failure that poisoned the address would
            // leave the card missing for good, long after the site came back.
            val source = FakeSource(mapOf(url to html))
            val repo = repository(source)
            source.failWith = PreviewFetchException("offline")
            assertEquals(LinkPreviewState.Unavailable, repo.refresh(url))

            source.failWith = null
            assertTrue(
                repo.refresh(url) is LinkPreviewState.Ready,
                "a failed fetch must not poison the next attempt",
            )
        }

    @Test
    fun `a stale entry stays on screen while its refresh is on the wire`() =
        runTest {
            // A site that is briefly unreachable must not blank a card that was
            // working: the stale entry stays until the refresh answers, and the new
            // page's own title is what replaces it.
            val pages = mutableMapOf(url to html)
            val source = FakeSource(pages)
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            val repo = repository(source, cache = cache, dispatcher = StandardTestDispatcher(testScheduler))
            repo.refresh(url)
            runCurrent()

            // Six hours later the entry is stale, and the page answers with a new title.
            clock.advance(kotlin.time.Duration.parse("7h"))
            pages[url] = html.replace("The page title", "The new title")
            val gate = CompletableDeferred<Unit>()
            source.holds[url] = gate

            val pending = async { repo.refresh(url) }
            runCurrent()

            val shown = repo.observe(url).first()
            assertTrue(shown is LinkPreviewState.Ready, "the stale entry is still an entry")
            assertEquals("The page title", (shown as LinkPreviewState.Ready).preview.title)

            gate.complete(Unit)
            runCurrent()

            val answer = pending.await()
            assertTrue(answer is LinkPreviewState.Ready)
            assertEquals("The new title", (answer as LinkPreviewState.Ready).preview.title)
        }

    @Test
    fun `an entry evicted while its cover is in flight never gets the cover`() =
        runTest {
            val imageUrl = "https://example.com/cover.png"
            val source = FakeSource(mapOf(url to html), mapOf(imageUrl to byteArrayOf(1, 2, 3)))
            val gate = CompletableDeferred<Unit>().also { source.holds[imageUrl] = it }
            val files = FakePreviewImageStorage()
            val cache = LinkPreviewCache(MemoryPreferences(), files, clock)
            val repo = repository(source, cache = cache)

            val refresh = async { repo.refresh(url) }
            runCurrent()

            // The page is stored, and the cover is on the wire.
            assertNotNull(cache.cached(url))

            // The entry is pushed out by the bound while the cover is in flight.
            clock.advance(kotlin.time.Duration.parse("1h"))
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(
                    LinkPreview(
                        url = "https://example.com/$index",
                        siteName = "Example",
                        title = "A page",
                        description = null,
                        imageUrl = null,
                        fetchedAt = clock.now().toEpochMilliseconds(),
                    ),
                )
                clock.advance(kotlin.time.Duration.parse("1h"))
            }
            assertNull(cache.cached(url), "the entry must be gone before the cover arrives")

            gate.complete(Unit)
            refresh.await()

            assertTrue(files.ids().isEmpty(), "a cover for an entry that is gone must not be written")
            assertNull(cache.cached(url), "the entry that was evicted is not brought back by the cover")
        }
}
