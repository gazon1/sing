package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The picture that is written and the entry that owns it must agree, even when the
 * coroutine that wrote it is cancelled.
 *
 * A write that is interrupted leaves a file on the disk, and from that moment the
 * file is either owned by an entry or owned by nobody. A cancellation between the
 * two states is a file nobody cleans up until the next start of the app, so the
 * transition has to end in one of them whatever the caller does.
 */
@Tag("fast")
class LinkPreviewCacheCancellationTest {
    /**
     * A store that can be stopped at a chosen moment.
     *
     * The two gates are the two moments a cancellation can land in: before the
     * change is applied, and after it was applied but before the caller heard
     * about it. The second one is the case a store commits and then fails, and it
     * is the reason the cache reads the record again before it takes a file away.
     */
    private class StoppableStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        /** When set, the update waits at this gate before it changes anything. */
        var gateBefore: CompletableDeferred<Unit>? = null

        /** When set, the update waits at this gate after it committed the change. */
        var gateAfter: CompletableDeferred<Unit>? = null

        /** When true, the update refuses the change and changes nothing. */
        var refuses = false

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            gateBefore?.await()
            if (refuses) error("The store refused the change")
            val next = transform(state.value)
            state.value = next
            gateAfter?.await()
            return next
        }
    }

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-01-01T00:00:00Z"))
    private val files = FakePreviewImageStorage()
    private var imageCounter = 0

    private fun cache(store: DataStore<Preferences> = StoppableStore()) =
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

    /** A cache whose entry already owns a picture, under [image]. */
    private suspend fun cacheWithPicture(
        store: DataStore<Preferences>,
        key: String,
        image: String,
    ): LinkPreviewCache {
        val cache = cache(store)
        cache.put(preview(key, image))
        assertNotNull(cache.putImage(key, image, byteArrayOf(1)), "the first picture has to be published")
        // The page is fetched again and expects its picture once more, so the next
        // publication has a picture of its own to write.
        cache.put(preview(key, image))
        return cache
    }

    @Test
    fun `a cancellation before the publication takes the new file away again`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cacheWithPicture(store, key, image)
            // The store waits before it changes anything, so a cancellation that
            // lands there cannot change the record either.
            store.gateBefore = CompletableDeferred()

            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            // The write is over and the file is on the disk. The caller is
            // cancelled before the metadata can name the file.
            files.onWrite = { job.cancel() }

            val outcome = runCatching { scope.async { cache.putImage(key, image, byteArrayOf(2)) }.await() }

            assertTrue(
                outcome.exceptionOrNull() is CancellationException,
                "the cancellation has to reach the caller, not be swallowed",
            )
            assertEquals(
                setOf("img-0"),
                files.ids(),
                "the file nobody owns must not survive the cancellation that abandoned it",
            )
            assertEquals("/previews/img-0.img", cache.imagePathOrNull(key), "the entry keeps the picture it owned")
            assertNotNull(
                cache.pendingImageUrl(key),
                "the picture the entry still expects stays pending, so it can be fetched again",
            )
        }

    @Test
    fun `a cancellation after the publication leaves the entry and the disk in agreement`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cacheWithPicture(store, key, image)
            val versionBefore = assertNotNull(assertNotNull(cache.ready(key)).image).version
            // The store commits the change and waits afterwards: the caller is
            // cancelled after the commit and before it hears about it.
            store.gateAfter = CompletableDeferred()

            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            val task = scope.async { cache.putImage(key, image, byteArrayOf(2)) }
            advanceUntilIdle()
            job.cancel()
            store.gateAfter?.complete(Unit)

            val outcome = runCatching { task.await() }

            assertTrue(
                outcome.exceptionOrNull() is CancellationException,
                "the cancellation has to reach the caller, not be swallowed",
            )
            assertEquals("/previews/img-1.img", cache.imagePathOrNull(key), "the published picture stays published")
            assertEquals(
                setOf("img-1"),
                files.ids(),
                "the file of the picture the entry gave up has to go, and the new one has to stay",
            )
            assertNull(cache.pendingImageUrl(key), "a published picture leaves no pending picture behind")
            assertTrue(
                assertNotNull(assertNotNull(cache.ready(key)).image).version > versionBefore,
                "the readers have to hear that the picture of the entry changed",
            )
        }

    @Test
    fun `a cancellation during the write leaves no file behind`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cache(store)
            cache.put(preview(key, image))
            files.writeGate = CompletableDeferred()

            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            val task = scope.async { cache.putImage(key, image, byteArrayOf(1)) }
            advanceUntilIdle()
            job.cancel()

            val outcome = runCatching { task.await() }

            assertTrue(outcome.exceptionOrNull() is CancellationException, "the cancellation has to reach the caller")
            assertTrue(files.ids().isEmpty(), "a write that was cancelled leaves nothing behind")
            assertNull(cache.imagePathOrNull(key), "the entry owns no picture")
        }

    @Test
    fun `a store that refuses the change leaves no file behind`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cache(store)
            cache.put(preview(key, image))
            // The store refuses the change from here on.
            store.refuses = true

            val outcome = runCatching { cache.putImage(key, image, byteArrayOf(1)) }

            assertTrue(outcome.exceptionOrNull() is IllegalStateException, "the failure of the store is the caller's")
            assertTrue(files.ids().isEmpty(), "the file nobody owns must not survive a refused change")
            assertNull(cache.imagePathOrNull(key), "the entry owns no picture")
        }

    @Test
    fun `a cancelled publication can be tried again`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cacheWithPicture(store, key, image)
            store.gateBefore = CompletableDeferred()

            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            files.onWrite = { job.cancel() }
            val outcome = runCatching { scope.async { cache.putImage(key, image, byteArrayOf(2)) }.await() }
            assertTrue(outcome.exceptionOrNull() is CancellationException, "the cancellation has to reach the caller")

            files.onWrite = null
            store.gateBefore?.complete(Unit)
            val path = assertNotNull(cache.putImage(key, image, byteArrayOf(3)), "the caller may try again")

            assertEquals("/previews/img-2.img", path)
            assertEquals(setOf("img-2"), files.ids(), "the files of the failed attempt are gone, the new one is there")
            assertEquals("/previews/img-2.img", cache.imagePathOrNull(key))
        }

    @Test
    fun `the reconciler keeps the file of a live entry after a cancelled publication`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cacheWithPicture(store, key, image)
            store.gateBefore = CompletableDeferred()

            val job = Job()
            val scope = CoroutineScope(coroutineContext + job)
            files.onWrite = { job.cancel() }
            val outcome = runCatching { scope.async { cache.putImage(key, image, byteArrayOf(2)) }.await() }
            assertTrue(outcome.exceptionOrNull() is CancellationException, "the cancellation has to reach the caller")

            store.gateBefore?.complete(Unit)
            cache.reconcile()
            cache.reconcile()

            assertEquals(setOf("img-0"), files.ids(), "the file of a live entry survives the sweep")
            assertEquals("/previews/img-0.img", cache.imagePathOrNull(key))
        }

    @Test
    fun `a publication whose old file cannot be deleted still publishes`() =
        runTest {
            val store = StoppableStore()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            val cache = cacheWithPicture(store, key, image)
            files.deleteFailsFor += "img-0"

            val path = assertNotNull(cache.putImage(key, image, byteArrayOf(2)))

            assertEquals("/previews/img-1.img", path)
            assertEquals("/previews/img-1.img", cache.imagePathOrNull(key), "the entry shows the picture it owns")
            assertEquals(
                setOf("img-0", "img-1"),
                files.ids(),
                "the file that could not be deleted stays for the reconciler to try again",
            )
        }
}
