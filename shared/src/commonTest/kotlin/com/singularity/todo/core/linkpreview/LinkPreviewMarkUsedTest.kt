package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The stamp of a use is bookkeeping, not the card.
 *
 * The slot marks a use from the collector that publishes the preview, so a store
 * that refuses the mark takes the observation down with it unless the failure is
 * kept where it belongs: reported, and out of the way of the card.
 */
@Tag("fast")
@OptIn(ExperimentalCoroutinesApi::class)
class LinkPreviewMarkUsedTest {
    /** A store that can be told to refuse every write. */
    private class MemoryPreferences : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        /** When set, every write fails with it. */
        var failUpdatesWith: Throwable? = null

        /**
         * When set, every write waits at this gate before it changes anything.
         *
         * The gate is what lets a test hold the cache's own lock: a write that is
         * waiting here is a write that still holds it.
         */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            failUpdatesWith?.let { throw it }
            gate?.await()
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    /** Keeps what was logged, so a test can say that a failure was reported. */
    private class CapturingLogWriter : LogWriter() {
        val entries = mutableListOf<Pair<Severity, String>>()

        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            entries += severity to message
        }
    }

    /** Answers one page, so the cache has an entry to stamp. */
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
    private val html =
        """
        <meta property="og:title" content="The page title">
        <meta property="og:description" content="The page description">
        <meta property="og:site_name" content="Example">
        """.trimIndent()

    private fun repository(
        store: MemoryPreferences,
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): LinkPreviewRepositoryImpl {
        val cache = LinkPreviewCache(store, FakePreviewImageStorage(), clock)
        return LinkPreviewRepositoryImpl(
            source = OnePage(html),
            cache = cache,
            linkPreviewsEnabled = MutableStateFlow(true),
            clock = clock,
            dispatcher = dispatcher,
        )
    }

    @Test
    fun `a use the store refuses is reported and leaves the preview alone`() =
        runTest {
            // The stamp of a use is bookkeeping. A store that cannot take it must
            // not take the card down with it, and it must not pass silently either.
            val store = MemoryPreferences()
            val repo = repository(store)
            repo.refresh(url)

            // Past the coalescing window, so the stamp is written at all.
            clock.advance(kotlin.time.Duration.parse("6m"))
            store.failUpdatesWith = IllegalStateException("the store is unhappy")
            val writer = CapturingLogWriter()
            // The logger is global state: the writer is put back the way it was found,
            // or it keeps receiving the messages of every test that runs after this
            // one — and holds this test's writer alive with it.
            val previousWriters = Logger.config.logWriterList.toList()
            Logger.setLogWriters(previousWriters + writer)
            try {
                repo.markUsed(url)

                assertTrue(
                    writer.entries.any { it.first == Severity.Warn && it.second.contains("could not be recorded") },
                    "a use that cannot be recorded must be reported; entries=${writer.entries.map { it.second }}",
                )
            } finally {
                Logger.setLogWriters(previousWriters)
            }
            val shown = repo.observe(url).first()
            assertTrue(shown is LinkPreviewState.Ready, "the preview survives a use that could not be recorded")
        }

    @Test
    fun `a cancelled use is not swallowed`() =
        runTest {
            // A cancellation is not a bookkeeping failure: it is the caller saying
            // that it is leaving, and it has to reach the caller.
            val store = MemoryPreferences()
            val repo = repository(store)
            repo.refresh(url)

            clock.advance(kotlin.time.Duration.parse("6m"))
            store.failUpdatesWith = CancellationException("the use was cancelled")

            val failure = assertFailsWith<CancellationException> { repo.markUsed(url) }
            assertEquals("the use was cancelled", failure.message)
        }

    @Test
    fun `the observation survives a use the store refuses`() =
        runTest {
            // The slot marks a use from its collector. A store that refuses the mark
            // must not end the collector: the card keeps being published afterwards.
            val other = "https://example.com/other"
            val store = MemoryPreferences()
            val repo = repository(store)
            repo.refresh(url)
            repo.refresh(other)

            clock.advance(kotlin.time.Duration.parse("6m"))
            store.failUpdatesWith = IllegalStateException("the store is unhappy")

            val urls = MutableStateFlow<String?>(url)
            val slot = LinkPreviewSlot(repo, backgroundScope, urls) { urls.value }
            runCurrent()
            assertTrue(slot.state.value is LinkPreviewState.Ready, "the first card is published")

            urls.value = other
            runCurrent()
            val shown = slot.state.value
            assertTrue(
                shown is LinkPreviewState.Ready && shown.preview.url == other,
                "the collector keeps publishing after a use that could not be recorded; shown=$shown",
            )
        }

    @Test
    fun `two uses that overlap keep the stamp of the last one`() =
        runTest {
            // Two uses that overlap: the second one happens while the first one is
            // still waiting for the lock. The stamp that ends up on disk has to be
            // the newer of the two — an entry that carries the older stamp sits at
            // the back of the LRU order for a use that really happened, and can be
            // pushed out while it is being looked at.
            val store = MemoryPreferences()
            val cache = LinkPreviewCache(store, FakePreviewImageStorage(), clock)
            val key = PreviewUrls.keyOf(url)
            val page =
                LinkPreview(
                    url = url,
                    siteName = "Example",
                    title = "The page title",
                    description = "The page description",
                    imageUrl = null,
                    fetchedAt = clock.now().toEpochMilliseconds(),
                )
            cache.put(page)

            // A write that waits in the store is a write that still holds the
            // cache's lock, so the two uses below have to wait for it.
            store.gate = CompletableDeferred()
            val holder = backgroundScope.async { cache.put(page) }
            runCurrent()

            // The first use happens now, and waits for the lock.
            clock.advance(kotlin.time.Duration.parse("6m"))
            val first = backgroundScope.async { cache.markUsed(key) }
            runCurrent()

            // The second use happens while the first one is still waiting.
            clock.advance(kotlin.time.Duration.parse("1m"))
            val second = backgroundScope.async { cache.markUsed(key) }
            runCurrent()

            store.gate?.complete(Unit)
            advanceUntilIdle()
            holder.await()
            first.await()
            second.await()

            assertEquals(
                clock.now().toEpochMilliseconds(),
                stampOf(store, key),
                "the stamp of a use has to be the newest of the uses that happened",
            )
        }

    /** The stamp the store holds for [key], read from the store itself. */
    private suspend fun stampOf(
        store: MemoryPreferences,
        key: String,
    ): Long? {
        val codec = PreviewRecordCodec()
        val prefs = store.data.first()
        val raw = prefs[codec.entryKey(key)] ?: return null
        return codec.decode(raw)?.lastAccessedAt
    }
}
