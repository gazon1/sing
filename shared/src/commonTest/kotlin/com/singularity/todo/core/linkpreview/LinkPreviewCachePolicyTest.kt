package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertContentEquals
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

    /** Fills the cache with entries that were never used, one hour apart. */
    private suspend fun fill(
        cache: LinkPreviewCache,
        count: Int,
        prefix: String = "f",
    ) {
        repeat(count) { index ->
            cache.put(preview("https://example.com/$prefix$index"))
            clock.advance(kotlin.time.Duration.parse("1h"))
        }
    }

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

    // ---------------------------------------------------------------------
    // A refresh is not a use.
    // ---------------------------------------------------------------------

    @Test
    fun `a network refresh does not move an entry in the LRU order`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/b"))

            // The page is fetched again: the entry gets new text and nothing else.
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/a", at = clock.now().toEpochMilliseconds()))

            fill(cache, LinkPreviewCache.MAX_ENTRIES - 2)
            val evicted = cache.put(preview("https://example.com/new")).evicted

            assertEquals(1, evicted)
            assertNull(
                cache.cached("https://example.com/a"),
                "a refreshed entry is not a used entry: it must not move to the back of the LRU order",
            )
            assertNotNull(cache.cached("https://example.com/b"), "the entry nobody used goes first")
        }

    @Test
    fun `a refreshed entry does not survive ahead of an entry that was really used`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/b"))

            // The user opens B: that is a use, and it is the only thing that counts.
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.markUsed("https://example.com/b")

            // A is fetched again in the background, which is not a use.
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/a", at = clock.now().toEpochMilliseconds()))

            fill(cache, LinkPreviewCache.MAX_ENTRIES - 2)
            val evicted = cache.put(preview("https://example.com/new")).evicted

            assertEquals(1, evicted)
            assertNull(cache.cached("https://example.com/a"), "a refresh must not buy an entry a place")
            assertNotNull(cache.cached("https://example.com/b"), "an entry that was used must survive")
        }

    @Test
    fun `a refresh does not extend the retention of an entry nobody used`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))

            // A month later the entry has not been used by anybody.
            clock.advance(kotlin.time.Duration.parse("31d"))
            cache.put(preview("https://example.com/a", at = clock.now().toEpochMilliseconds()))

            assertNull(
                cache.cached("https://example.com/a"),
                "a refresh must not keep an entry nobody used alive for another month",
            )
        }

    @Test
    fun `a real use moves an entry in the LRU order`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.put(preview("https://example.com/b"))

            // The older entry is the one that is opened again.
            clock.advance(kotlin.time.Duration.parse("1h"))
            cache.markUsed("https://example.com/a")

            fill(cache, LinkPreviewCache.MAX_ENTRIES - 2)
            val evicted = cache.put(preview("https://example.com/new")).evicted

            assertEquals(1, evicted)
            assertNotNull(cache.cached("https://example.com/a"), "the entry that was used must survive")
            assertNull(cache.cached("https://example.com/b"), "the entry nobody used goes first")
        }

    @Test
    fun `a refresh after the clock went backwards does not keep an entry alive for ever`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a"))

            // The clock is set back: the entry's stamp is now in the future.
            clock.setNow(kotlin.time.Instant.parse("2025-12-31T00:00:00Z"))
            cache.put(preview("https://example.com/a", at = clock.now().toEpochMilliseconds()))

            assertNotNull(cache.cached("https://example.com/a"), "the entry is still there")

            // A month later in the new timeline the entry is as old as any other.
            clock.advance(kotlin.time.Duration.parse("31d"))
            cache.put(preview("https://example.com/b"))

            assertNull(
                cache.cached("https://example.com/a"),
                "a stamp from the future must not keep an entry for ever",
            )
        }

    // ---------------------------------------------------------------------
    // The budget is a statement about the disk.
    // ---------------------------------------------------------------------

    @Test
    fun `a file nobody owns counts against the disk budget`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            // A file a process that died before it published it left behind.
            files.putUnpublished("orphan", ByteArray(6))
            // And the disk refuses to give it back.
            files.deleteFailsFor += "orphan"

            cache.reconcile()

            assertTrue(
                files.ids().contains("orphan"),
                "the orphan could not be deleted, so it is still bytes on the disk",
            )
            assertEquals(
                6L,
                files.list().sumOf { it.sizeBytes },
                "the picture of the live entry was given up to the orphan that would not go",
            )
            assertNull(
                cache.imagePathOrNull("https://example.com/a"),
                "a file nobody owns is bytes on the disk like any other",
            )
            assertNotNull(cache.cached("https://example.com/a"), "the text of the entry stays")
        }

    @Test
    fun `a file nobody owns that cannot be deleted still counts against the budget`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            files.putUnpublished("orphan", ByteArray(12))
            files.deleteFailsFor += "orphan"

            cache.reconcile()

            assertEquals(
                12L,
                files.list().sumOf { it.sizeBytes },
                "the file that could not be deleted is still bytes on the disk",
            )
            assertNull(
                cache.imagePathOrNull("https://example.com/a"),
                "the orphan counts against the budget, so a live picture has to give way",
            )
            assertNotNull(cache.cached("https://example.com/a"), "the text of the entry stays")
        }

    @Test
    fun `a picture that cannot be deleted does not make the budget look met`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            // The oldest picture cannot be deleted, so it stays on the disk.
            files.deleteFailsFor += "img-0"
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            cache.put(preview("https://example.com/b", imageUrl = "https://example.com/b.png"))
            cache.putImage("https://example.com/b", "https://example.com/b.png", ByteArray(6))

            cache.reconcile()

            assertEquals(
                6L,
                files.list().sumOf { it.sizeBytes },
                "the disk is measured again after every delete, not on what the delete was meant to do",
            )
            assertNull(cache.imagePathOrNull("https://example.com/a"), "the picture that is on its way out is gone")
            assertNull(
                cache.imagePathOrNull("https://example.com/b"),
                "the budget is still over, so the next picture goes as well",
            )
            assertNotNull(cache.cached("https://example.com/a"), "the text of an entry stays")
            assertNotNull(cache.cached("https://example.com/b"), "the text of an entry stays")
        }

    @Test
    fun `a file nobody owns is given up before a picture an entry owns`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            files.putUnpublished("orphan", ByteArray(6))

            // A new picture is written, and the budget is enforced on the way out.
            cache.put(preview("https://example.com/b", imageUrl = "https://example.com/b.png"))
            cache.putImage("https://example.com/b", "https://example.com/b.png", ByteArray(6))

            assertFalse(files.ids().contains("orphan"), "a file nobody owns is the first thing to go")
            assertNotNull(
                cache.imagePathOrNull("https://example.com/b"),
                "the newest picture survives once the orphan is gone",
            )
            assertTrue(files.list().sumOf { it.sizeBytes } <= 10L, "the disk is inside the budget")
        }

    @Test
    fun `a cleanup does not take the picture of an entry that is still there`() =
        runTest {
            val cache = cache()
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(2))
            cache.put(preview("https://example.com/b", imageUrl = "https://example.com/b.png"))
            cache.putImage("https://example.com/b", "https://example.com/b.png", ByteArray(2))
            files.putUnpublished("orphan", ByteArray(1))

            cache.reconcile()

            assertFalse(files.deleteAttempts.contains("img-0"), "the picture of a live entry is not up for deletion")
            assertNotNull(cache.imagePathOrNull("https://example.com/a"))
            assertNotNull(cache.imagePathOrNull("https://example.com/b"))
        }

    @Test
    fun `a later reconciliation clears what a failed cleanup left behind`() =
        runTest {
            val cache = cache(maxImageBytes = 10L)
            cache.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            cache.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(6))
            files.putUnpublished("orphan", ByteArray(6))
            files.deleteFailsFor += "orphan"

            cache.reconcile()
            assertTrue(files.ids().contains("orphan"), "the file is still there: the delete was refused")

            // The disk can take the delete now.
            files.deleteFailsFor -= "orphan"
            cache.reconcile()

            assertFalse(files.ids().contains("orphan"), "the orphan goes once it can")
            assertNotNull(cache.cached("https://example.com/a"), "the text of the entry stays")
        }

    // ---------------------------------------------------------------------
    // The three crash boundaries.
    // ---------------------------------------------------------------------

    @Test
    fun `a restart removes a file that was written but never published`() =
        runTest {
            val store = MemoryPreferences()
            val first = cache(store)
            first.put(preview("https://example.com/a", imageUrl = "https://example.com/a.png"))
            first.putImage("https://example.com/a", "https://example.com/a.png", ByteArray(2))
            // The process died between the write and the publication.
            files.putUnpublished("orphan", ByteArray(3))

            val restarted = cache(store)
            restarted.reconcile()

            assertEquals(setOf("img-0"), files.ids(), "the orphan goes and the live picture stays")
            assertNotNull(restarted.imagePathOrNull("https://example.com/a"), "the live picture stays")
            assertEquals("A page", restarted.cached("https://example.com/a")?.title)
        }

    @Test
    fun `a restart keeps the new picture and removes the one it replaced`() =
        runTest {
            val store = MemoryPreferences()
            val first = cache(store)
            val key = "https://example.com/a"
            first.put(preview(key, imageUrl = "https://example.com/one.png"))
            first.putImage(key, "https://example.com/one.png", ByteArray(2))
            // The replacement is published, and the process dies before the old file
            // is deleted.
            files.deletesFail = true
            first.put(preview(key, imageUrl = "https://example.com/two.png"))
            first.putImage(key, "https://example.com/two.png", ByteArray(3))
            files.deletesFail = false

            val restarted = cache(store)
            restarted.reconcile()

            assertEquals(setOf("img-1"), files.ids(), "the file of the old picture is an orphan and goes")
            assertNotNull(restarted.imagePathOrNull(key), "the picture the metadata names stays")
            assertContentEquals(ByteArray(3), files.bytesOf("img-1"), "the new picture is the one that is shown")
        }

    @Test
    fun `a restart removes a file whose owner is gone and keeps every live picture`() =
        runTest {
            val store = MemoryPreferences()
            val first = cache(store)
            val a = "https://example.com/a"
            val b = "https://example.com/b"
            first.put(preview(a, imageUrl = "https://example.com/a.png"))
            first.putImage(a, "https://example.com/a.png", ByteArray(2))
            first.put(preview(b, imageUrl = "https://example.com/b.png"))
            first.putImage(b, "https://example.com/b.png", ByteArray(2))
            // A's ownership is gone, and the process dies before the file is deleted.
            files.deletesFail = true
            first.put(preview(a, imageUrl = "https://example.com/other.png"))
            files.deletesFail = false

            val restarted = cache(store)
            restarted.reconcile()

            assertEquals(setOf("img-1"), files.ids(), "only the file whose owner is gone may go")
            assertNotNull(restarted.imagePathOrNull(b), "a live entry must not lose its picture")
            assertNull(restarted.imagePathOrNull(a), "the entry that gave the picture up has none")
            assertEquals("A page", restarted.cached(a)?.title)
            assertEquals("A page", restarted.cached(b)?.title)
        }

    // ---------------------------------------------------------------------
    // The races the ownership protocol has to survive.
    // ---------------------------------------------------------------------

    @Test
    fun `an eviction that lands while a picture is being written leaves no orphan`() =
        runTest {
            val cache = cache()
            val doomed = "https://example.com/doomed"
            val live = "https://example.com/live"
            cache.put(preview(doomed, imageUrl = "https://example.com/doomed.png"))
            cache.put(preview(live, imageUrl = "https://example.com/live.png"))
            cache.putImage(live, "https://example.com/live.png", ByteArray(2))
            // A month later the entry nobody used is gone, and the one that is used
            // stays.
            clock.advance(kotlin.time.Duration.parse("31d"))
            cache.markUsed(live)

            // The write of the second picture waits, so the eviction lands while the
            // file is still being written.
            val gate = CompletableDeferred<Unit>()
            files.writeGate = gate
            val writing = async { cache.putImage(doomed, "https://example.com/doomed.png", ByteArray(3)) }
            runCurrent()
            val eviction = async { cache.put(preview("https://example.com/new")) }
            runCurrent()

            gate.complete(Unit)
            writing.await()
            eviction.await()

            assertNull(cache.cached(doomed), "the entry the retention age pushed out is gone")
            assertEquals(
                setOf("img-0"),
                files.ids(),
                "the picture of the evicted entry must not stay on the disk as an orphan",
            )
            assertNotNull(cache.imagePathOrNull(live), "the picture of the live entry stays")
        }

    @Test
    fun `two writes cannot publish the same file id`() =
        runTest {
            val cache = LinkPreviewCache(MemoryPreferences(), files, clock, { "same-id" })
            val a = "https://example.com/a"
            val b = "https://example.com/b"
            cache.put(preview(a, imageUrl = "https://example.com/a.png"))
            cache.put(preview(b, imageUrl = "https://example.com/b.png"))

            assertNotNull(cache.putImage(a, "https://example.com/a.png", ByteArray(1)))
            assertNull(
                cache.putImage(b, "https://example.com/b.png", ByteArray(2)),
                "an id that is taken is not written again",
            )

            assertContentEquals(ByteArray(1), files.bytesOf("same-id"), "the published file is not overwritten")
            assertNotNull(cache.imagePathOrNull(a), "the entry that published the file keeps it")
            assertNull(cache.imagePathOrNull(b), "the entry that could not publish a file has none")
        }

    @Test
    fun `a cancelled write publishes nothing and loses no ownership`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            cache.put(preview(key, imageUrl = "https://example.com/a.png"))

            val gate = CompletableDeferred<Unit>()
            files.writeGate = gate
            val writing = async { cache.putImage(key, "https://example.com/a.png", ByteArray(2)) }
            runCurrent()
            writing.cancel()
            writing.join()

            assertTrue(files.ids().isEmpty(), "a cancelled write leaves no file behind")
            assertNull(cache.imagePathOrNull(key), "a cancelled write publishes nothing")
            assertNotNull(cache.cached(key), "the entry itself is untouched")
        }
}
