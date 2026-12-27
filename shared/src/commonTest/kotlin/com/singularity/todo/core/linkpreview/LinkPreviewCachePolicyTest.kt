package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The three policies of the cache, and the files that go with them.
 *
 * Freshness says when to fetch a page again, retention says when to forget one, and
 * the count says how many are kept. The pictures have a budget of their own. Each of
 * these tests is about one of those, and about what happens to the file when the
 * entry it belongs to goes.
 */
@Tag("fast")
class LinkPreviewCachePolicyTest {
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

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-01-01T00:00:00Z"))
    private val files = FakePreviewImageStorage()
    private var imageCounter = 0

    private fun cache(
        store: DataStore<Preferences> = MemoryPreferences(),
        images: PreviewImageStorage = files,
        maxImageBytes: Long = LinkPreviewCache.MAX_IMAGE_TOTAL_BYTES,
    ) = LinkPreviewCache(store, images, clock, { "img-" + imageCounter++ }, maxImageBytes)

    private fun preview(
        url: String,
        imageUrl: String? = null,
        at: Long = clock.now().toEpochMilliseconds(),
    ) = LinkPreview(
        url = url,
        siteName = "Example",
        title = "A page",
        description = null,
        imageUrl = imageUrl,
        fetchedAt = at,
    )

    @Test
    fun `a preview used recently is kept ahead of an older, unused one`() =
        runTest {
            val cache = cache()
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(preview("https://example.com/$index"))
                clock.advance(kotlin.time.Duration.parse("1h"))
            }
            // The oldest entry is the one that is looked at again.
            cache.markUsed("https://example.com/0")
            clock.advance(kotlin.time.Duration.parse("1h"))

            val evicted = cache.put(preview("https://example.com/new")).evicted

            assertEquals(1, evicted)
            assertNotNull(cache.cached("https://example.com/0"), "the entry that was used again must survive")
            assertNull(cache.cached("https://example.com/1"), "the entry nobody used must go first")
        }

    @Test
    fun `an entry nobody has used for longer than the retention age is forgotten`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/old"))
            clock.advance(kotlin.time.Duration.parse("31d"))
            cache.put(preview("https://example.com/new"))

            assertNull(cache.cached("https://example.com/old"), "an abandoned entry must not stay for ever")
            assertNotNull(cache.cached("https://example.com/new"))
        }

    @Test
    fun `a stale entry is still there until retention says otherwise`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            clock.advance(kotlin.time.Duration.parse("7h"))
            cache.put(preview("https://example.com/b"))

            assertNotNull(cache.cached("https://example.com/a"), "a stale entry is refreshed, not deleted")
            assertFalse(cache.isFresh("https://example.com/a"))
        }

    @Test
    fun `the pictures stay inside the disk budget`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            cache.put(preview("https://example.com/b", imageUrl = "https://example.com/b.png"))
            cache.putImage("https://example.com/b", "https://example.com/b.png", ByteArray(6))

            val total = files.list().sumOf { it.sizeBytes }
            assertTrue(total <= 10L, "the pictures must not take more than the budget, but they took " + total)
        }

    @Test
    fun `evicting a picture leaves its text behind`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            cache.put(preview("https://example.com/b", imageUrl = "https://example.com/b.png"))
            cache.putImage("https://example.com/b", "https://example.com/b.png", ByteArray(6))

            val kept = assertNotNull(cache.cached("https://example.com/b"))
            assertEquals("A page", kept.title, "the text of an entry whose picture was evicted must stay")
            assertNull(cache.imagePathOrNull("https://example.com/a"), "the oldest picture is the one that goes")
            assertNotNull(cache.imagePathOrNull("https://example.com/b"))
        }

    @Test
    fun `a file nobody points at is removed and a file a live entry points at is kept`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(2))
            // A file written by a process that died before it named it.
            files.putUnpublished("orphan", ByteArray(3))

            cache.reconcile()

            assertEquals(1, files.ids().size, "the orphan must go and the file of the live entry must stay")
            assertNotNull(cache.imagePathOrNull("https://example.com/a"))
        }

    @Test
    fun `a picture for an entry that is gone is not written`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            cache.put(preview(key, imageUrl = "https://example.com/a.png"))
            // The entry nobody has used since it was written is the one the bound
            // pushes out.
            clock.advance(kotlin.time.Duration.parse("1h"))
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(preview("https://example.com/n$index"))
                clock.advance(kotlin.time.Duration.parse("1h"))
            }
            // The entry is pushed out by the bound.
            assertNull(cache.cached(key))

            assertNull(cache.putImage(key, "https://example.com/a.png", ByteArray(4)))
            assertTrue(files.ids().isEmpty(), "a picture nobody owns must not be left on disk")
        }

    @Test
    fun `a record written before the new fields existed still reads`() =
        runTest {
            val store = MemoryPreferences()
            val cache = cache(store)
            store.edit { prefs ->
                prefs[stringPreferencesKey("link_preview.v1." + PreviewUrls.keyOf("https://example.com/a"))] =
                    """{"url":"https://example.com/a","title":"An older entry","fetchedAt":1000}"""
            }

            val stored = assertNotNull(cache.cached("https://example.com/a"))
            assertEquals("An older entry", stored.title)
            assertNull(cache.imagePathOrNull("https://example.com/a"), "an older record owns no picture")
        }

    @Test
    fun `the clock going backwards does not keep an entry for ever`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            clock.advance(kotlin.time.Duration.parse("10d"))
            // The clock is set back: the entry's stamp is now in the future.
            clock.setNow(kotlin.time.Instant.parse("2026-01-01T00:00:00Z"))
            cache.put(preview("https://example.com/b"))

            assertNotNull(cache.cached("https://example.com/a"), "the entry is still there")

            // A month later in the new timeline, the entry is as old as any other.
            clock.advance(kotlin.time.Duration.parse("31d"))
            cache.put(preview("https://example.com/c"))

            assertNull(
                cache.cached("https://example.com/a"),
                "a stamp from the future must not keep an entry for ever",
            )
        }
}
