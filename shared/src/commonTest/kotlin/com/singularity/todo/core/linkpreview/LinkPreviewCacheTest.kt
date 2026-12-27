package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.MapFileSystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The cache answers without a fetch, keeps its bounds, and expires.
 *
 * The clock is the injected one, so "six hours later" is a value rather than a wait.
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

    private fun cache(
        store: DataStore<Preferences> = MemoryPreferences(),
        files: FileSystem = MapFileSystem(),
    ) = LinkPreviewCache(store, files, "/previews", clock)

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
    fun `an image is stored under the address and read back`() =
        runTest {
            val cache = cache()
            val url = "https://example.com/a"
            assertNull(cache.putImage(url, byteArrayOf(9, 9)))
            cache.put(preview(url).copy(imageUrl = "https://example.com/cover.png"))
            val path = assertNotNull(cache.putImage(url, byteArrayOf(9, 9)))
            assertTrue(path.startsWith("/previews/"))
            assertEquals(path, cache.imagePathOrNull("https://example.com/a"))

            val first = assertNotNull(cache.ready(url)?.image)
            assertEquals(path, cache.putImage(url, byteArrayOf(8, 8)))
            val replaced = assertNotNull(cache.ready(url)?.image)
            assertEquals(first.path, replaced.path)
            assertEquals(first.version + 1, replaced.version)
        }

    @Test
    fun `the cache keeps its bound by dropping the oldest address`() =
        runTest {
            val cache = cache()
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(preview("https://example.com/$index", at = index.toLong()))
            }
            val evicted = cache.put(preview("https://example.com/new", at = 10_000L)).evicted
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
            val files = MapFileSystem()
            val cache = cache(files = files)
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png"))
            cache.putImage("https://example.com/a", byteArrayOf(1, 2, 3))
            assertTrue(cache.imagePathOrNull("https://example.com/a") != null)

            // The page now names a different picture: the old file must not survive to be
            // shown beside the new title.
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/two.png"))

            assertNull(cache.imagePathOrNull("https://example.com/a"))
        }

    @Test
    fun `an image survives a refresh that names the same one`() =
        runTest {
            val files = MapFileSystem()
            val cache = cache(files = files)
            val entry = preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png")
            cache.put(entry)
            cache.putImage("https://example.com/a", byteArrayOf(1))
            cache.put(entry)
            assertTrue(cache.imagePathOrNull("https://example.com/a") != null)
        }

    @Test
    fun `distinct long image addresses cannot share a file through the stored prefix`() =
        runTest {
            val cache = cache()
            val prefix = "https://example.com/" + "x".repeat(LinkPreviewCache.MAX_URL_CHARS)
            val entry = preview("https://example.com/a").copy(imageUrl = "$prefix/one.png")
            cache.put(entry)
            assertNotNull(cache.putImage(entry.url, byteArrayOf(1)))

            cache.put(entry.copy(imageUrl = "$prefix/two.png"))

            assertNull(cache.ready(entry.url)?.image)
        }

    @Test
    fun `an undeletable old image does not suppress new text or appear beside it`() =
        runTest {
            val files = MapFileSystem()
            val cache =
                cache(
                    files =
                        object : FileSystem by files {
                            override suspend fun delete(path: String): Boolean = false
                        },
                )
            val entry = preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png")
            cache.put(entry)
            assertNotNull(cache.putImage(entry.url, byteArrayOf(1)))
            assertNotNull(cache.ready(entry.url)?.image)

            cache.put(entry.copy(title = "New title", imageUrl = "https://example.com/two.png"))

            val ready = assertNotNull(cache.ready(entry.url))
            assertEquals("New title", ready.preview.title)
            assertNull(ready.image)
            assertTrue(files.exists(cache.imagePath(entry.url)))
        }

    @Test
    fun `dismissals are bounded like entries`() =
        runTest {
            val cache = cache()
            repeat(LinkPreviewCache.MAX_ENTRIES + 5) { index ->
                cache.hide("https://example.com/$index")
            }
            // The most recent dismissals are the ones a person is still living with.
            assertTrue(cache.observeHidden("https://example.com/${LinkPreviewCache.MAX_ENTRIES + 4}").first())
        }

    @Test
    fun `an evicted entry takes its image with it`() =
        runTest {
            val files = MapFileSystem()
            val cache = cache(files = files)
            // A non-normalised address on purpose: the entry's key is not the string the
            // preview carries, and the first version of the eviction path passed the
            // address where a key was expected — so every evicted file leaked.
            repeat(LinkPreviewCache.MAX_ENTRIES) { index ->
                cache.put(preview("HTTPS://Example.COM/$index", at = index.toLong()))
            }
            val oldestUrl = "HTTPS://Example.COM/0"
            cache.put(preview(oldestUrl).copy(imageUrl = "https://example.com/cover.png"))
            val oldest = PreviewUrls.keyOf(oldestUrl)
            cache.putImage(oldest, byteArrayOf(1))
            assertTrue(cache.imagePathOrNull(oldest) != null)
            // The precondition: the file is on disk before the eviction, so the check
            // below proves a deletion rather than a file that was never written.
            assertTrue(files.exists(cache.imagePath(oldest)))

            val outcome = cache.put(preview("HTTPS://Example.COM/new", at = 10_000L))

            assertEquals(1, outcome.evicted)
            assertNull(
                cache.imagePathOrNull(oldest),
                "the image of an evicted entry must not survive it — an orphan file is shown as current",
            )
            // The file itself, not only the reference to it.
            assertFalse(
                files.exists(cache.imagePath(oldest)),
                "the image file of an evicted entry must be deleted, not only unreferenced",
            )
        }

    @Test
    fun `an evicted entry takes only its own image with it`() =
        runTest {
            val files = MapFileSystem()
            val cache = cache(files = files)
            // Two live entries, each with its own picture. The bound pushes the oldest
            // one out — and only that one's file may go with it: a file a live entry
            // still points at is the picture that entry shows.
            val kept = PreviewUrls.keyOf("https://example.com/kept")
            cache.put(preview("https://example.com/kept", at = 500L).copy(imageUrl = "https://example.com/kept.png"))
            cache.putImage(kept, byteArrayOf(1))
            repeat(LinkPreviewCache.MAX_ENTRIES - 1) { index ->
                cache.put(preview("https://example.com/$index", at = index.toLong() + 1))
            }
            val oldestUrl = "https://example.com/0"
            cache.put(preview(oldestUrl, at = 1L).copy(imageUrl = "https://example.com/oldest.png"))
            val oldest = PreviewUrls.keyOf(oldestUrl)
            cache.putImage(oldest, byteArrayOf(2))
            // The preconditions: both pictures are on disk before the eviction, so the
            // checks below prove a deletion and a survival rather than a file that was
            // never written.
            assertTrue(files.exists(cache.imagePath(oldest)))
            assertTrue(files.exists(cache.imagePath(kept)))

            val outcome = cache.put(preview("https://example.com/new", at = 10_000L))

            assertEquals(1, outcome.evicted)
            assertNull(cache.cached(oldest))
            assertNull(
                cache.imagePathOrNull(oldest),
                "the image of an evicted entry must not survive it",
            )
            assertNotNull(
                cache.imagePathOrNull(kept),
                "another entry's image must survive the eviction of this one",
            )
            // The file itself, not only the reference to it: an evicted picture left on
            // disk is an orphan that nothing ever shows and nothing ever removes.
            assertFalse(
                files.exists(cache.imagePath(oldest)),
                "the image file of an evicted entry must be deleted, not only unreferenced",
            )
            assertTrue(
                files.exists(cache.imagePath(kept)),
                "the image file of a live entry must survive the eviction of another one",
            )
        }

    @Test
    fun `a replaced entry takes only its own image with it`() =
        runTest {
            val files = MapFileSystem()
            val cache = cache(files = files)
            val other = PreviewUrls.keyOf("https://example.com/other")
            cache.put(preview("https://example.com/other").copy(imageUrl = "https://example.com/other.png"))
            cache.putImage(other, byteArrayOf(3))

            val replaced = PreviewUrls.keyOf("https://example.com/a")
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/one.png"))
            cache.putImage(replaced, byteArrayOf(1))
            // The precondition: the file is on disk before the replacement, so the check
            // below proves a deletion rather than a file that was never written.
            assertTrue(files.exists(cache.imagePath(replaced)))
            assertTrue(files.exists(cache.imagePath(other)))
            // The page now names a different picture, so the old file goes.
            cache.put(preview("https://example.com/a").copy(imageUrl = "https://example.com/two.png"))

            assertNull(cache.imagePathOrNull(replaced))
            assertNotNull(
                cache.imagePathOrNull(other),
                "another entry's image must survive the replacement of this one",
            )
            // The file itself, not only the reference to it.
            assertFalse(
                files.exists(cache.imagePath(replaced)),
                "the image file of a replaced entry must be deleted, not only unreferenced",
            )
            assertTrue(
                files.exists(cache.imagePath(other)),
                "the image file of another entry must survive the replacement of this one",
            )
        }

    @Test
    fun `dismissals stay bounded when nothing but dismissing happens`() =
        runTest {
            // A person can dismiss cards all day without opening a page that is not
            // already cached, so `put` is never called and a bound that lives only there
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
