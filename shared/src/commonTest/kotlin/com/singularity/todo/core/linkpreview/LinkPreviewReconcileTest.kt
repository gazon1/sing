@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import com.singularity.todo.test.fakes.FakePreviewImageStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reconciliation: the recovery from a process that died in the middle of the
 * ownership transition.
 *
 * The transition has three steps — the file is written, the metadata names it, the
 * file it replaces is deleted — and a process can die between any two of them. What
 * is left behind is a file nobody points at, and the reconciliation is what finds it
 * and removes it.
 *
 * The two properties that matter are the ones that are easy to lose: the sweep must
 * not take a file that a live entry owns, and it must not decide about a file on the
 * strength of a state that was read before the file got its owner. The tests below
 * hold the cache at a chosen moment — at the door of the write, at the gate of the
 * store — rather than racing it, so that what they prove is the behaviour and not
 * the luck of the scheduler.
 */
@Tag("fast")
class LinkPreviewReconcileTest {
    /**
     * A store that can be held at the gate of a change.
     *
     * The gate is where a publication waits: the file is on the disk and the
     * metadata does not name it yet, which is the state a process can die in.
     */
    private class GatedStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data = state

        /** When set, the update waits at this gate before it changes anything. */
        var gateBefore: CompletableDeferred<Unit>? = null

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            gateBefore?.await()
            val next = transform(state.value)
            state.value = next
            return next
        }
    }

    private val clock = FakeClock(kotlin.time.Instant.parse("2026-01-01T00:00:00Z"))
    private val files = FakePreviewImageStorage()
    private var imageCounter = 0

    private fun cache(store: DataStore<Preferences> = GatedStore()) =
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

    @Test
    fun `a reconciliation that runs twice finds nothing the second time`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            cache.put(preview(key, image))
            assertNotNull(cache.putImage(key, image, byteArrayOf(1)))
            // A file that was written and never published: the process died in
            // the window between the two.
            files.putUnpublished("orphan", ByteArray(8))

            cache.reconcile()

            assertEquals(setOf("img-0"), files.ids(), "the file nobody points at goes, the one that is owned stays")
            val attemptsAfterTheFirst = files.deleteAttempts.size

            cache.reconcile()

            assertEquals(setOf("img-0"), files.ids(), "the second reconciliation takes nothing away")
            assertEquals(
                attemptsAfterTheFirst,
                files.deleteAttempts.size,
                "the second reconciliation does not even try to delete the file of a live entry",
            )
        }

    @Test
    fun `a file that was written and never published goes on the next reconciliation`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            cache.put(preview(key, image))
            assertNotNull(cache.putImage(key, image, byteArrayOf(1)))
            files.putUnpublished("orphan", ByteArray(8))

            cache.reconcile()

            assertEquals(
                setOf("img-0"),
                files.ids(),
                "the orphan is gone and the picture of the live entry is still there",
            )
            assertEquals("/previews/img-0.img", cache.imagePathOrNull(key), "the live entry still shows its picture")
        }

    @Test
    fun `an entry whose picture is gone keeps its text`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            cache.put(preview(key, image))
            assertNotNull(cache.putImage(key, image, byteArrayOf(1)))
            // The file is gone from under the cache: a sync, a cleanup, a disk that
            // lost it. The entry still names it.
            files.delete("img-0")

            cache.reconcile()

            assertEquals("A page", cache.cached(key)?.title, "the text of the entry is worth more than its picture")
            assertNull(cache.imagePathOrNull(key), "a picture that is not on the disk is not shown")
        }

    @Test
    fun `a reconciliation that waits for a picture being written does not take the file away`() =
        runTest {
            val cache = cache()
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            cache.put(preview(key, image))
            // The write waits at the door while the reconciliation comes in.
            val gate = CompletableDeferred<Unit>()
            files.writeGate = gate

            val publication = async { cache.putImage(key, image, byteArrayOf(1)) }
            runCurrent()
            val reconciliation = async { cache.reconcile() }
            runCurrent()

            // The write goes in, the picture is published, and only then does the
            // reconciliation look at the directory.
            gate.complete(Unit)
            advanceUntilIdle()

            assertNotNull(publication.await(), "the picture is published")
            reconciliation.await()
            assertEquals(
                setOf("img-0"),
                files.ids(),
                "the file that got an owner must not be taken away by the sweep that was waiting for it",
            )
            assertEquals("/previews/img-0.img", cache.imagePathOrNull(key), "the entry shows the picture it owns")
        }

    @Test
    fun `a reconciliation that waits for a publication does not take the file away`() =
        runTest {
            val store = GatedStore()
            val cache = cache(store)
            val key = "https://example.com/a"
            val image = "https://example.com/cover.png"
            cache.put(preview(key, image))
            // The store holds the change: the file is on the disk and the metadata
            // does not name it yet. This is the state a process can die in, and the
            // state a sweep that decides on a stale reading would take the file
            // away from.
            val gate = CompletableDeferred<Unit>()
            store.gateBefore = gate

            val publication = async { cache.putImage(key, image, byteArrayOf(1)) }
            runCurrent()
            val reconciliation = async { cache.reconcile() }
            runCurrent()

            assertTrue(
                files.ids().contains("img-0"),
                "the file is on the disk before the metadata names it",
            )

            gate.complete(Unit)
            advanceUntilIdle()

            assertNotNull(publication.await(), "the picture is published")
            reconciliation.await()
            assertEquals(
                setOf("img-0"),
                files.ids(),
                "the file that got an owner while the sweep was waiting must not be taken away",
            )
            assertEquals("/previews/img-0.img", cache.imagePathOrNull(key), "the entry shows the picture it owns")
        }
}
