package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The sweep that brings the files and the store back into agreement.
 *
 * It runs once — a sweep of the whole store on every opening would cost more than
 * the cache is worth — but "once" must mean "once it worked". A sweep that failed
 * has brought nothing into agreement, and a sweep that was never tried again leaves
 * the files and the store apart until the process restarts.
 */
@Tag("fast")
class LinkPreviewReconcileRetryTest {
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
     * A directory that can be unreadable once, and that can be read slowly.
     *
     * Both are the disk's own failures: a directory that cannot be listed, and a
     * listing that takes its time. The first is what a failed sweep looks like, and
     * the second is what makes two callers meet at the same sweep.
     */
    private class UnreadableDirectory : PreviewImageStorage {
        private val files = mutableMapOf<String, ByteArray>()

        /** How many times the directory was read. */
        var listings = 0
            private set

        /** When set, the listing waits for it. */
        var gate: CompletableDeferred<Unit>? = null

        /** When true, the first listing fails as if the directory could not be read. */
        var firstListingFails = false

        override suspend fun write(
            imageId: String,
            bytes: ByteArray,
        ): Boolean {
            files[imageId] = bytes
            return true
        }

        override suspend fun delete(imageId: String): Boolean = files.remove(imageId) != null

        override suspend fun list(): List<StoredPreviewImage> {
            listings += 1
            if (listings == 1 && firstListingFails) error("the directory could not be read")
            gate?.await()
            return files.map { (id, bytes) -> StoredPreviewImage(id = id, sizeBytes = bytes.size.toLong()) }
        }

        override suspend fun exists(imageId: String): Boolean = imageId in files

        override fun pathOf(imageId: String): String = "/previews/$imageId.img"

        /** Puts a file here without anybody publishing it — an orphan. */
        fun orphan(
            id: String,
            bytes: ByteArray,
        ) {
            files[id] = bytes
        }

        /** The names of the files that are there. */
        fun ids(): Set<String> = files.keys.toSet()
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
    fun `a sweep that failed is tried again, and the orphan goes then`() =
        runTest {
            val directory = UnreadableDirectory()
            directory.firstListingFails = true
            directory.orphan("orphan", ByteArray(8))
            val cache = LinkPreviewCache(MemoryPreferences(), directory, clock)
            val repository = repository(cache, UnconfinedTestDispatcher(testScheduler))

            // The first sweep cannot read the directory and brings nothing into
            // agreement.
            repository.refresh(url)
            assertTrue(
                "orphan" in directory.ids(),
                "a sweep that failed leaves the file it could not judge alone",
            )

            // The next opening sweeps again — the failure was not the sweep's verdict
            // on the cache, it was the sweep's own failure.
            repository.refresh(url)

            assertFalse(
                "orphan" in directory.ids(),
                "the retry removes the file nobody points at: ${directory.ids()}",
            )
        }

    @Test
    fun `two callers at once share one sweep`() =
        runTest {
            val directory = UnreadableDirectory()
            val cache = LinkPreviewCache(MemoryPreferences(), directory, clock)
            val repository = repository(cache, UnconfinedTestDispatcher(testScheduler))
            val gate = CompletableDeferred<Unit>()
            directory.gate = gate

            val first = async { repository.refresh(url) }
            runCurrent()
            val second = async { repository.refresh(url) }
            runCurrent()

            // While the sweep is in flight, the second caller is waiting for it
            // rather than sweeping the whole store a second time.
            assertEquals(
                1,
                directory.listings,
                "two callers share one sweep: the directory must be read once while the sweep runs",
            )

            gate.complete(Unit)
            first.await()
            second.await()

            // One sweep reads the directory twice: once for the files nobody points
            // at, once for the budget. A second sweep would make it four.
            assertTrue(
                directory.listings <= 2,
                "two callers share one sweep; the directory was read ${directory.listings} times",
            )
        }
}
