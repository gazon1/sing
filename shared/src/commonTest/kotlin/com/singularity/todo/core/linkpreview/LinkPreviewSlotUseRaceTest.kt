package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The use of a card and the refresh that follows it.
 *
 * A card that is on screen is a card that was used, and the use is written by the
 * collector that published it. A refresh writes the cache too — and a write sweeps
 * the entries nobody has used for longer than the retention age. So the two writes
 * have an order, and the order that loses the entry is the one where the sweep runs
 * first: the card is on screen, the refresh forgets it, and the use that follows
 * finds nothing to stamp.
 *
 * The order is arranged here rather than waited for: the use is held at the door
 * while the refresh's write goes through, which is exactly the order in which the
 * card loses its entry.
 */
@Tag("fast")
class LinkPreviewSlotUseRaceTest {
    /** The smallest DataStore a test can use: one mutable preferences map. */
    private class MemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    /**
     * A repository whose two writes — the use and the refresh — happen when the
     * test says so.
     *
     * The use of the card waits at [useGate] before it reaches the cache, so the
     * refresh's write can go first — the order in which the card loses its entry.
     * The refresh writes the very entry the card shows, so the sweep in that write
     * is the sweep that decides the entry's life.
     */
    private class ControlledRepository(private val cache: LinkPreviewCache, private val preview: LinkPreview) :
        LinkPreviewRepository {
        /** The use of the card waits for this before it reaches the cache. */
        val useGate = CompletableDeferred<Unit>()

        override fun observe(url: String?): Flow<LinkPreviewState> = flowOf(LinkPreviewState.Ready(preview))

        override suspend fun refresh(url: String): LinkPreviewState {
            cache.put(preview)
            return LinkPreviewState.Ready(preview)
        }

        override suspend fun hide(url: String) = Unit

        override suspend fun markUsed(url: String) {
            useGate.await()
            cache.markUsed(PreviewUrls.keyOf(url))
        }
    }

    /** Answers one page, so a refresh has something to write. */
    private class OnePage(private val html: String) : PageSource {
        override suspend fun fetch(
            url: String,
            maxBytes: Int,
            kind: FetchKind,
        ): FetchedPage =
            FetchedPage(
                finalUrl = url,
                bytes = html.encodeToByteArray(),
                contentType = "text/html",
            )
    }

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-02-01T00:00:00Z"))
    private val url = "https://example.com/post"
    private val html = "<meta property=\"og:title\" content=\"The page title\">"

    private fun preview(at: Long = clock.now().toEpochMilliseconds()) =
        LinkPreview(
            url = url,
            siteName = "Example",
            title = "A page",
            description = null,
            imageUrl = null,
            fetchedAt = at,
        )

    /**
     * The repository under test.
     *
     * The dispatcher is handed in rather than hardcoded: a test that names a
     * dispatcher itself cannot be told apart from production code that does.
     */
    private fun repository(
        cache: LinkPreviewCache,
        dispatcher: CoroutineDispatcher,
    ) = LinkPreviewRepositoryImpl(
        source = OnePage(html),
        cache = cache,
        linkPreviewsEnabled = MutableStateFlow(true),
        clock = clock,
        dispatcher = dispatcher,
    )

    @Test
    fun `the card on screen survives the refresh that follows it`() =
        runTest {
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            // The entry was written a long time ago and never used since: it is
            // past the retention age, and a refresh that swept it would drop it.
            cache.put(preview())
            clock.advance(kotlin.time.Duration.parse("31d"))

            val controlled = ControlledRepository(cache, preview())
            val slot = LinkPreviewSlot(controlled, backgroundScope, flowOf(url)) { url }
            runCurrent()
            // The card is published and its use is waiting at the door.
            assertNotNull(cache.cached(url), "the card is on screen, so the entry is there")

            slot.refresh(url)
            runCurrent()

            assertNotNull(
                cache.cached(url),
                "a refresh must not sweep the entry whose card is on screen",
            )

            controlled.useGate.complete(Unit)
            runCurrent()

            assertNotNull(
                cache.cached(url),
                "the preview that was really shown survives the refresh",
            )
        }

    @Test
    fun `a refresh on its own does not keep an abandoned entry alive`() =
        runTest {
            val cache = LinkPreviewCache(MemoryPreferences(), FakePreviewImageStorage(), clock)
            cache.put(preview())
            clock.advance(kotlin.time.Duration.parse("31d"))

            val repository = repository(cache, UnconfinedTestDispatcher(testScheduler))

            // Nobody looked at the card: the refresh is not a use, and it must not
            // extend the entry's own retention.
            repository.refresh(url)

            assertNull(
                cache.cached(url),
                "a refresh is not a use: the abandoned entry goes",
            )
        }
}
