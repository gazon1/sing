package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The cache answers without a fetch, keeps its bounds, and expires.
 *
 * The clock is the injected one, so "six hours later" and "a month later" are values
 * rather than waits.
 */
@Tag("fast")
class LinkPreviewCacheTest {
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
        at: Long = 0L,
    ) = LinkPreview(
        url = url,
        siteName = "Example",
        title = "A page",
        description = "What it is",
        imageUrl = null,
        fetchedAt = at,
    )

    @Test
    fun `a stored preview comes back`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            assertEquals("A page", cache.cached("https://example.com/a")?.title)
        }

    @Test
    fun `a missing address has no entry`() =
        runTest {
            assertNull(cache().cached("https://example.com/none"))
        }

    @Test
    fun `the entry is keyed by the normalised address`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a#top"))
            assertEquals("A page", cache.cached(PreviewUrls.keyOf("HTTPS://Example.com/a"))?.title)
        }

    @Test
    fun `an entry older than the refresh window is not fresh`() =
        runTest {
            val cache = cache()
            val now = clock.now().toEpochMilliseconds()
            cache.put(preview("https://example.com/a", at = now - LinkPreviewCache.REFRESH_AFTER_MILLIS - 1))
            assertFalse(cache.isFresh("https://example.com/a"))
        }

    @Test
    fun `a recent entry is fresh, which is what stops a refetch on every opening`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a", at = clock.now().toEpochMilliseconds()))
            assertTrue(cache.isFresh("https://example.com/a"))
        }

    @Test
    fun `hiding is remembered against the address`() =
        runTest {
            val cache = cache()
            cache.hide("https://example.com/a")
            assertTrue(cache.observeHidden("https://example.com/a").first())
            assertFalse(cache.observeHidden("https://example.com/b").first())
        }

    @Test
    fun `an image is stored under the entry and read back`() =
        runTest {
            val cache = cache()
            val url = "https://example.com/a"
            val image = "https://example.com/cover.png"
            assertNull(cache.putImage(url, image, byteArrayOf(9, 9)), "there is no entry to own a cover yet")
            val entry = preview(url).copy(imageUrl = image)
            cache.put(entry)
            val path = assertNotNull(cache.putImage(url, image, byteArrayOf(9, 9)))
            assertTrue(path.startsWith("/previews/"))
            assertEquals(path, cache.imagePathOrNull(url))
            assertContentEquals(byteArrayOf(9, 9), files.bytesAt(path))

            val ready = assertNotNull(cache.ready(url))
            assertEquals(path, assertNotNull(ready.image).path)
        }

    @Test
    fun `a replacement accepts only its own cover`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val oldImage = "https://example.com/old.png"
            val currentImage = "https://example.com/new.png"
            val old = preview(key).copy(imageUrl = oldImage)
            val current = old.copy(title = "New title", imageUrl = currentImage)
            val oldBytes = byteArrayOf(1)
            val currentBytes = byteArrayOf(2)

            cache.put(old)
            cache.put(current)
            assertNull(cache.putImage(key, oldImage, oldBytes), "bytes downloaded for the old entry must be rejected")
            assertNull(cache.ready(key)?.image)

            val path = assertNotNull(cache.putImage(key, currentImage, currentBytes))
            val ready = assertNotNull(cache.ready(key))
            assertEquals(current, ready.preview)
            assertContentEquals(currentBytes, files.bytesAt(path))

            assertNull(cache.putImage(key, oldImage, oldBytes))
            assertEquals(ready, cache.ready(key))
            assertContentEquals(currentBytes, files.bytesAt(path))
        }

    @Test
    fun `a partial disk write leaves the text preview without a cover`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val entry = preview(key).copy(imageUrl = image)
            cache.put(entry)
            files.writesFail = true

            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(1, 2)) }
            assertEquals(LinkPreviewState.Ready(entry), cache.ready(key))
            assertTrue(files.ids().isEmpty())
        }

    @Test
    fun `the cache keeps its bound by dropping the least recently used`() =
        runTest {
            val cache = cache()
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(preview("https://example.com/$index"))
                clock.advance(kotlin.time.Duration.parse("1h"))
            }
            val evicted = cache.put(preview("https://example.com/new")).evicted
            assertEquals(1, evicted)
            assertNull(cache.cached("https://example.com/0"))
            assertEquals("A page", cache.cached("https://example.com/new")?.title)
        }

    @Test
    fun `a cache under the bound evicts nothing`() =
        runTest {
            val cache = cache()
            assertEquals(0, cache.put(preview("https://example.com/a")).evicted)
        }

    @Test
    fun `a stored preview survives a store that also carries unrelated settings`() =
        runTest {
            val store = MemoryPreferences()
            store.edit { it[booleanPreferencesKey("tasks.link_previews_enabled")] = true }
            val cache = cache(store)
            cache.put(preview("https://example.com/a"))
            assertEquals("A page", cache.cached("https://example.com/a")?.title)
        }

    @Test
    fun `an oversized field is cut to what the card holds`() =
        runTest {
            val cache = cache()
            val huge = "x".repeat(10_000)
            cache.put(
                LinkPreview(
                    url = "https://example.com/a",
                    siteName = huge,
                    title = huge,
                    description = huge,
                    imageUrl = "https://example.com/$huge",
                    fetchedAt = 0L,
                ),
            )
            val stored = cache.cached("https://example.com/a")!!
            assertEquals(LinkPreviewCache.MAX_TITLE_CHARS, stored.title.length)
            assertEquals(LinkPreviewCache.MAX_SITE_CHARS, stored.siteName!!.length)
            assertEquals(LinkPreviewCache.MAX_DESCRIPTION_CHARS, stored.description!!.length)
            assertEquals(LinkPreviewCache.MAX_URL_CHARS, stored.imageUrl!!.length)
        }

    @Test
    fun `an image is dropped when a refresh names a different one`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png"))
            cache.putImage("https://example.com/a", "https://example.com/one.png", byteArrayOf(1, 2, 3))
            assertTrue(cache.imagePathOrNull("https://example.com/a") != null)

            // The page now names a different picture: the old file must not survive to be
            // shown beside the new title.
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/two.png"))

            assertNull(cache.imagePathOrNull("https://example.com/a"))
            assertTrue(files.ids().isEmpty(), "the file of the replaced picture must be deleted, not only unreferenced")
        }

    @Test
    fun `a download cannot restore a cover removed from metadata`() =
        runTest {
            val cache = cache()
            val entry = preview("https://example.com/a").copy(imageUrl = "https://example.com/cover.png")
            cache.put(entry)
            val withoutCover = entry.copy(imageUrl = null)
            cache.put(withoutCover)

            assertNull(cache.putImage(entry.url, assertNotNull(entry.imageUrl), byteArrayOf(1)))
            assertEquals(LinkPreviewState.Ready(withoutCover), cache.ready(entry.url))
            assertNull(cache.imagePathOrNull(entry.url))
        }

    @Test
    fun `an image survives a refresh that names the same one`() =
        runTest {
            val cache = cache()
            val entry = preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png")
            cache.put(entry)
            cache.putImage("https://example.com/a", assertNotNull(entry.imageUrl), byteArrayOf(1))
            assertTrue(cache.imagePathOrNull("https://example.com/a") != null)
        }

    @Test
    fun `distinct long image addresses cannot share a file through the stored prefix`() =
        runTest {
            val cache = cache()
            val prefix = "https://example.com/" + "x".repeat(LinkPreviewCache.MAX_URL_CHARS)
            val oldImage = "$prefix/one.png"
            val currentImage = "$prefix/two.png"
            val entry = preview("https://example.com/a").copy(imageUrl = oldImage)
            cache.put(entry)
            assertNotNull(cache.putImage(entry.url, oldImage, byteArrayOf(1)))

            cache.put(entry.copy(imageUrl = currentImage))

            assertNull(cache.putImage(entry.url, oldImage, byteArrayOf(1)))
            assertNull(cache.ready(entry.url)?.image)
            val current = byteArrayOf(2)
            val path = assertNotNull(cache.putImage(entry.url, currentImage, current))
            assertContentEquals(current, files.bytesAt(path))
        }

    @Test
    fun `an undeletable old image does not suppress new text or appear beside it`() =
        runTest {
            val cache = cache()
            val entry = preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png")
            cache.put(entry)
            cache.putImage(entry.url, assertNotNull(entry.imageUrl), byteArrayOf(1))
            assertNotNull(cache.ready(entry.url)?.image)
            files.deletesFail = true

            cache.put(entry.copy(title = "New title", imageUrl = "https://example.com/two.png"))

            val ready = assertNotNull(cache.ready(entry.url))
            assertEquals("New title", ready.preview.title)
            assertNull(ready.image, "a picture the entry no longer names must not be shown")
        }

    @Test
    fun `dismissals are bounded like entries`() =
        runTest {
            val cache = cache()
            repeat(LinkPreviewCache.MAX_ENTRIES + 5) { index ->
                cache.hide("https://example.com/$index")
            }
            // The most recent dismissals are the ones a person is still living with.
            assertTrue(cache.observeHidden("https://example.com/" + (LinkPreviewCache.MAX_ENTRIES + 4)).first())
        }

    @Test
    fun `an evicted entry takes its image with it`() =
        runTest {
            val cache = cache()
            // The oldest entry is the one nobody has used since it was written, and
            // it is the one the bound pushes out — so it is the one whose file has
            // to go with it.
            val oldest = PreviewUrls.keyOf("https://example.com/oldest")
            cache.put(preview("https://example.com/oldest").copy(imageUrl = "https://example.com/cover.png"))
            cache.putImage(oldest, "https://example.com/cover.png", byteArrayOf(1))
            clock.advance(kotlin.time.Duration.parse("1h"))
            repeat(LinkPreviewCache.MAX_ENTRIES - 1) { index ->
                cache.put(preview("HTTPS://Example.COM/n$index"))
                clock.advance(kotlin.time.Duration.parse("1h"))
            }
            assertTrue(cache.imagePathOrNull(oldest) != null)

            val outcome = cache.put(preview("HTTPS://Example.COM/new"))

            assertEquals(1, outcome.evicted)
            assertNull(cache.putImage(oldest, "https://example.com/cover.png", byteArrayOf(4)))
            assertNull(
                cache.imagePathOrNull(oldest),
                "the image of an evicted entry must not survive it — an orphan file is shown as current",
            )
            assertTrue(
                files.ids().isEmpty(),
                "the image file of an evicted entry must be deleted, not only unreferenced",
            )
        }

    @Test
    fun `an evicted entry takes only its own image with it`() =
        runTest {
            val cache = cache()
            // Two live entries, each with its own picture. The bound pushes the oldest
            // one out — and only that one's file may go with it: a file a live entry
            // still points at is the picture that entry shows.
            val kept = PreviewUrls.keyOf("https://example.com/kept")
            val oldest = PreviewUrls.keyOf("https://example.com/oldest")
            cache.put(preview("https://example.com/oldest").copy(imageUrl = "https://example.com/oldest.png"))
            cache.putImage(oldest, "https://example.com/oldest.png", byteArrayOf(2))
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/kept").copy(imageUrl = "https://example.com/kept.png"))
            cache.putImage(kept, "https://example.com/kept.png", byteArrayOf(1))
            clock.advance(kotlin.time.Duration.parse("1h"))
            repeat(LinkPreviewCache.MAX_ENTRIES - 2) { index ->
                cache.put(preview("https://example.com/f$index"))
                clock.advance(kotlin.time.Duration.parse("1h"))
            }

            val outcome = cache.put(preview("https://example.com/new"))

            assertEquals(1, outcome.evicted)
            assertNull(cache.cached(oldest))
            assertNull(cache.imagePathOrNull(oldest), "the image of an evicted entry must not survive it")
            assertNotNull(
                cache.imagePathOrNull(kept),
                "another entry's image must survive the eviction of this one",
            )
            assertEquals(1, files.ids().size, "only the evicted entry's picture may go")
        }

    @Test
    fun `a replaced entry takes only its own image with it`() =
        runTest {
            val cache = cache()
            val other = PreviewUrls.keyOf("https://example.com/other")
            cache.put(preview("https://example.com/other").copy(imageUrl = "https://example.com/other.png"))
            cache.putImage(other, "https://example.com/other.png", byteArrayOf(3))

            val replaced = PreviewUrls.keyOf("https://example.com/a")
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png"))
            cache.putImage(replaced, "https://example.com/one.png", byteArrayOf(1))
            // The page now names a different picture, so the old file goes.
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/two.png"))

            assertNull(cache.imagePathOrNull(replaced))
            assertNotNull(
                cache.imagePathOrNull(other),
                "another entry's image must survive the replacement of this one",
            )
            assertEquals(1, files.ids().size, "only the replaced entry's picture may go")
        }

    @Test
    fun `dismissals stay bounded when nothing but dismissing happens`() =
        runTest {
            // A person can dismiss cards all day without opening a page that is not
            // already cached, so "put" is never called and a bound that lives only there
            // never runs. The limit has to hold on the write that creates the record.
            val store = MemoryPreferences()
            val cache = cache(store)
            repeat(LinkPreviewCache.MAX_ENTRIES + 200) { index ->
                cache.hide("https://example.com/$index")
            }
            val markers =
                store.data.value
                    .asMap()
                    .keys
                    .count { it.name.startsWith("link_preview.hidden.") }
            assertEquals(LinkPreviewCache.MAX_ENTRIES, markers)
        }
}
