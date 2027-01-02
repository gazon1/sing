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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pending picture: the picture an entry expects and does not have yet.
 *
 * The pending picture is an **address**, not a file. The bytes are written and
 * published in one step, so there is no file on the disk that waits for a
 * publication to name it, and nothing for the reconciler to tell apart from an
 * orphan. What a pending picture is, then, is the promise that the picture can be
 * fetched again: the address survives a publication that was rolled back, and it is
 * taken away by a publication that succeeded.
 */
@Tag("fast")
class LinkPreviewPendingImageTest {
    /** A store that can refuse a change, and then stop refusing. */
    private class SwitchableStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        /** When true, the update refuses the change and changes nothing. */
        var refuses = false

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            if (refuses) error("The store refused the change")
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-01-01T00:00:00Z"))
    private val files = FakePreviewImageStorage()
    private var imageCounter = 0

    private fun cache(store: DataStore<Preferences> = SwitchableStore()) =
        LinkPreviewCache(store, files, clock, { "img-" + imageCounter++ })

    private fun preview(
        url: String,
        imageUrl: String? = null,
    ) = LinkPreview(
        url = url,
        siteName = "Example",
        title = "A page",
        description = "What it is",
        imageUrl = imageUrl,
        fetchedAt = clock.now().toEpochMilliseconds(),
    )

    private val key = "https://example.com/a"
    private val image = "https://example.com/cover.png"

    @Test
    fun `an entry that names a picture it does not have yet has it pending`() =
        runTest {
            val cache = cache()
            cache.put(preview(key, image))

            assertEquals(image, cache.pendingImageUrl(key), "the picture the entry expects is pending")
            assertTrue(files.ids().isEmpty(), "a pending picture is an address and not a file")
        }

    @Test
    fun `a rollback keeps the pending picture so that it can be fetched again`() =
        runTest {
            val store = SwitchableStore()
            val cache = cache(store)
            cache.put(preview(key, image))
            // The store refuses the publication.
            store.refuses = true

            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(1)) }

            assertEquals(
                image,
                cache.pendingImageUrl(key),
                "the picture the entry still expects stays pending, so it can be fetched again",
            )
            assertTrue(
                files.ids().isEmpty(),
                "the bytes of the failed attempt belong to nobody and go away",
            )
            assertNull(cache.imagePathOrNull(key), "the entry owns no picture")
        }

    @Test
    fun `a second rollback keeps the pending picture`() =
        runTest {
            val store = SwitchableStore()
            val cache = cache(store)
            cache.put(preview(key, image))
            store.refuses = true

            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(1)) }
            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(2)) }

            assertEquals(
                image,
                cache.pendingImageUrl(key),
                "a picture that was rolled back twice is still the picture the entry expects",
            )
            assertTrue(files.ids().isEmpty(), "no attempt leaves a file behind")
        }

    @Test
    fun `a retry after a rollback publishes the picture and takes the pending away`() =
        runTest {
            val store = SwitchableStore()
            val cache = cache(store)
            cache.put(preview(key, image))
            store.refuses = true
            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(1)) }

            // The store works again: the pending address is what lets the picture
            // be fetched and published without fetching the page again.
            store.refuses = false
            val path = assertNotNull(cache.putImage(key, image, byteArrayOf(2)), "the retry publishes the picture")

            assertEquals("/previews/img-1.img", path)
            assertEquals(setOf("img-1"), files.ids(), "the file of the failed attempt is gone, the new one is there")
            assertEquals("/previews/img-1.img", cache.imagePathOrNull(key), "the entry shows the picture it owns")
            assertNull(cache.pendingImageUrl(key), "a published picture leaves no pending picture behind")
        }

    @Test
    fun `a reconciliation keeps the pending picture of an entry`() =
        runTest {
            val store = SwitchableStore()
            val cache = cache(store)
            cache.put(preview(key, image))
            store.refuses = true
            assertFailsWith<IllegalStateException> { cache.putImage(key, image, byteArrayOf(1)) }

            store.refuses = false
            cache.reconcile()

            assertEquals(
                image,
                cache.pendingImageUrl(key),
                "the sweep does not take the pending picture away: it is not a file, it is an address",
            )
            assertEquals("A page", cache.cached(key)?.title, "the entry the picture belongs to is still there")
        }
}
