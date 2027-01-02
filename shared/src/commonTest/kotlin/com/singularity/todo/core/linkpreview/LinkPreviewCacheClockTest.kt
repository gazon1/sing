package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * The clock the policies trust, and what happens when it lies.
 *
 * The retention age and the LRU order are both statements about time, and a clock
 * that goes backwards turns them into statements about a moment that has not
 * happened yet. A stamp from the future must not keep an entry alive for ever, and
 * the correction of it must be *written*: a stamp that is corrected in memory and
 * forgotten on disk is corrected again at every sweep, and the metadata keeps
 * claiming a time that never was.
 *
 * The clock is the injected one, so "ten days back" and "thirty-one days later"
 * are values rather than waits.
 */
@Tag("fast")
class LinkPreviewCacheClockTest {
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

    private val start = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = FakeClock(start)
    private val files = FakePreviewImageStorage()
    private val codec = PreviewRecordCodec()
    private var imageCounter = 0

    private fun cache(store: DataStore<Preferences> = MemoryPreferences()) =
        LinkPreviewCache(store, files, clock, { "img-" + imageCounter++ })

    private fun preview(url: String) =
        LinkPreview(
            url = url,
            siteName = "Example",
            title = "A page",
            description = null,
            imageUrl = null,
            fetchedAt = clock.now().toEpochMilliseconds(),
        )

    /** The stored stamp of the entry for [url], as it is on disk. */
    private fun storedStamp(
        store: MemoryPreferences,
        url: String,
    ): Long? {
        val raw = store.data.value[codec.entryKey(PreviewUrls.keyOf(url))] ?: return null
        val record = assertNotNull(codec.decode(raw), "the entry is stored in a form this build cannot read")
        return record.lastAccessedAt
    }

    @Test
    fun `a stamp from the future is corrected in the metadata`() =
        runTest {
            val store = MemoryPreferences()
            val cache = cache(store)
            cache.put(preview("https://example.com/a"))
            assertEquals(start.toEpochMilliseconds(), storedStamp(store, "https://example.com/a"))

            // The clock is set back: the entry's stamp is now in the future.
            clock.setNow(start - Duration.parse("10d"))
            cache.put(preview("https://example.com/b"))

            assertEquals(
                clock.now().toEpochMilliseconds(),
                storedStamp(store, "https://example.com/a"),
                "the stamp from the future must be corrected in the metadata, not only in memory",
            )
        }

    @Test
    fun `a use is written to the metadata`() =
        runTest {
            val store = MemoryPreferences()
            val cache = cache(store)
            cache.put(preview("https://example.com/a"))

            // Past the coalescing window, so the use is a write and not a no-op.
            clock.advance(Duration.parse("1h"))
            cache.markUsed("https://example.com/a")

            assertEquals(
                clock.now().toEpochMilliseconds(),
                storedStamp(store, "https://example.com/a"),
                "the use must be in the metadata: the eviction order is built on it",
            )
        }

    @Test
    fun `a use under a clock that went backwards does not keep an entry for ever`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))

            // The clock is set back, and the entry is used in that new timeline.
            clock.setNow(start - Duration.parse("10d"))
            cache.put(preview("https://example.com/b"))
            cache.markUsed("https://example.com/a")

            // A month later the entry nobody has used is gone, whatever the clock
            // did before it.
            clock.advance(Duration.parse("31d"))
            cache.put(preview("https://example.com/c"))

            assertNull(
                cache.cached("https://example.com/a"),
                "a stamp from the future, and a use made while the clock was wrong, must not keep an entry alive",
            )
        }

    @Test
    fun `a stamp from the future does not outlive the retention age as the clock creeps forward`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))

            // The clock is set back by more than the retention age, so the entry's
            // stamp is far in the future.
            clock.setNow(start - Duration.parse("40d"))
            cache.put(preview("https://example.com/b"))

            // The clock creeps forward, a day at a time, and every day is a sweep.
            var days = 0
            while (cache.cached("https://example.com/a") != null && days < 40) {
                clock.advance(Duration.parse("1d"))
                cache.put(preview("https://example.com/f$days"))
                days++
            }

            assertNull(
                cache.cached("https://example.com/a"),
                "a stamp from the future must not keep an entry for ever, however slowly the clock moves",
            )
            assertTrue(
                days <= 32,
                "the entry must age like any other entry once its stamp is corrected, and not be kept by the stamp",
            )
        }
}
