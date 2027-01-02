package com.singularity.todo.core.linkpreview

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.singularity.todo.test.fakes.FakeClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * The cache and the storage together, on a real filesystem.
 *
 * The two halves of the picture ownership protocol live in different classes, and
 * each of them is proved on its own: the storage is proved against a real disk, and
 * the cache is proved against a storage double. What neither of them proves alone is
 * the chain — a write that fails on a real disk, the file it left behind, the
 * metadata that must not name it, and the reconciliation that removes it on the
 * next start.
 *
 * That is what this class is: the cache over the real Okio storage, over a real
 * directory, with a filesystem that fails exactly where it is told to. Every claim is
 * about the files that are on the disk, not about a call that was made.
 */
@Tag("slow")
@Tag("slow:data")
class LinkPreviewCacheOnDiskTest {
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

    private val clock = FakeClock(Instant.parse("2026-01-01T00:00:00Z"))
    private var imageCounter = 0

    /**
     * A directory of its own inside the temporary directory JUnit handed the test.
     *
     * JUnit removes the tree it created when the test ends, so nothing is left
     * behind on the disk of the machine that ran the test.
     */
    private fun tempDirectory(root: File): Path =
        Files.createTempDirectory(root.toPath(), "preview-cache-test").toString().toPath()

    private fun storageIn(
        directory: Path,
        fileSystem: FileSystem = FileSystem.SYSTEM,
    ) = OkioPreviewImageStorage(fileSystem = fileSystem, directory = directory)

    private fun cache(
        store: DataStore<Preferences>,
        images: PreviewImageStorage,
    ) = LinkPreviewCache(store, images, clock, { "img-" + imageCounter++ })

    private fun preview(
        url: String,
        imageUrl: String? = null,
    ) = LinkPreview(
        url = url,
        siteName = "Example",
        title = "A page",
        description = null,
        imageUrl = imageUrl,
        fetchedAt = clock.now().toEpochMilliseconds(),
    )

    @Test
    fun `a write that fails on the disk publishes nothing and leaves the file for the reconciler`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        // The close of the sink fails, and so does the cleanup that follows it:
        // the file the write opened stays on the disk.
        val broken = storageIn(directory, FaultInjectingFileSystem(failClose = true, failDelete = true))
        val cache = cache(store, broken)
        val key = "https://example.com/a"
        val image = "https://example.com/a.png"
        cache.put(preview(key, image))

        val failure = assertFailsWith<IOException> { cache.putImage(key, image, ByteArray(4)) }

        assertEquals("the sink could not be closed", failure.message, "the caller hears why the write failed")
        assertEquals(
            listOf("the file could not be deleted"),
            failure.suppressed.map { it.message },
            "the cleanup failure belongs to the write failure, not over it",
        )
        val ready = assertNotNull(cache.ready(key), "the text of the entry is still there")
        assertNull(ready.image, "a file that was not closed whole may not be published")
        assertTrue(broken.exists("img-0"), "the file the failed write opened is on the disk")
    }

    @Test
    fun `a restart removes the file a failed write left behind and keeps the live picture`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        // One filesystem for the whole test, whose refusals can be turned on
        // and off: the disk works while the live picture is written and stops
        // working while the doomed one is.
        val disk = FaultInjectingFileSystem()
        val storage = storageIn(directory, disk)
        val cache = cache(store, storage)
        val live = "https://example.com/live"
        cache.put(preview(live, "https://example.com/live.png"))
        assertNotNull(cache.putImage(live, "https://example.com/live.png", ByteArray(4)))
        val doomed = "https://example.com/doomed"
        cache.put(preview(doomed, "https://example.com/doomed.png"))

        // The disk starts refusing: the close of the sink fails, and so does the
        // cleanup that follows it, so the file the write opened stays behind.
        disk.failClose = true
        disk.failDelete = true
        assertFailsWith<IOException> {
            cache.putImage(doomed, "https://example.com/doomed.png", ByteArray(4))
        }

        // The process starts again: a new cache over the same store and the same
        // directory, and a disk that can be read and written now.
        disk.failClose = false
        disk.failDelete = false
        val restarted = cache(store, storage)
        restarted.reconcile()

        assertEquals(listOf("img-0"), storage.list().map { it.id }, "the orphan goes and the live picture stays")
        assertNotNull(restarted.imagePathOrNull(live), "a live entry must not lose its picture")
        assertNull(restarted.imagePathOrNull(doomed), "the entry whose write failed has no picture")
        assertEquals("A page", restarted.cached(doomed)?.title, "the text of the entry is untouched")
    }

    @Test
    fun `a picture that is deleted only after the metadata points elsewhere survives the refusal`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        // The delete is refused: the old file stays on the disk.
        val stubborn = storageIn(directory, FaultInjectingFileSystem(failDelete = true))
        val cache = cache(store, stubborn)
        val key = "https://example.com/a"
        cache.put(preview(key, "https://example.com/one.png"))
        assertNotNull(cache.putImage(key, "https://example.com/one.png", ByteArray(4)))

        // The page now names a different picture: the old file should go, and the
        // delete is refused.
        cache.put(preview(key, "https://example.com/two.png"))

        val ready = assertNotNull(cache.ready(key), "the text of the entry is still there")
        assertNull(ready.image, "a picture the entry no longer names must not be shown")
        assertTrue(stubborn.exists("img-0"), "the file that could not be deleted is still on the disk")

        // The next start finds it: it belongs to nobody and goes.
        val healthy = storageIn(directory)
        cache(store, healthy).reconcile()

        assertFalse(healthy.exists("img-0"), "the orphan goes once the disk can delete it")
    }

    @Test
    fun `a reconciliation that runs twice leaves the directory as it was`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        val storage = storageIn(directory)
        val cache = cache(store, storage)
        val key = "https://example.com/a"
        cache.put(preview(key, "https://example.com/a.png"))
        assertNotNull(cache.putImage(key, "https://example.com/a.png", ByteArray(4)))
        // The file a process that died between the write and the publication left.
        FileSystem.SYSTEM.write(directory / "orphan.img") { writeUtf8("orphan") }

        cache.reconcile()

        val afterTheFirst = storage.list().map { it.id to it.sizeBytes }
        assertEquals(listOf("img-0" to 4L), afterTheFirst, "the orphan goes and the live picture stays")

        cache.reconcile()

        assertEquals(
            afterTheFirst,
            storage.list().map { it.id to it.sizeBytes },
            "the second reconciliation finds nothing to do",
        )
        assertNotNull(cache.imagePathOrNull(key), "the live entry keeps its picture")
    }

    @Test
    fun `a file that is not an image is left alone by the reconciliation`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        val storage = storageIn(directory)
        val cache = cache(store, storage)
        val key = "https://example.com/a"
        cache.put(preview(key, "https://example.com/a.png"))
        assertNotNull(cache.putImage(key, "https://example.com/a.png", ByteArray(4)))
        // A file that is not an image: a temporary file of something else, or a
        // leftover of a program that shared the directory.
        FileSystem.SYSTEM.write(directory / "scratch.tmp") { writeUtf8("not an image") }

        cache.reconcile()

        assertTrue(
            FileSystem.SYSTEM.exists(directory / "scratch.tmp"),
            "a file that is not an image is not ours to delete",
        )
        assertEquals(
            listOf("img-0"),
            storage.list().map { it.id },
            "the picture of the live entry is the only image the storage holds",
        )
    }

    @Test
    fun `a file whose name is not a usable id is not an image of the cache`(
        @TempDir dir: File,
    ) = runTest {
        val directory = tempDirectory(dir)
        val store = MemoryPreferences()
        val storage = storageIn(directory)
        // A file that carries the suffix but names nothing: the storage cannot
        // write it, cannot look it up and cannot delete it through the port.
        FileSystem.SYSTEM.write(directory / ".img") { writeUtf8("nameless") }

        assertEquals(emptyList(), storage.list(), "a file that cannot be named is not an image of this storage")
        assertFalse(storage.delete(""), "and it cannot be deleted through the port either")

        val cache = cache(store, storage)
        cache.reconcile()

        assertTrue(
            FileSystem.SYSTEM.exists(directory / ".img"),
            "the file is not ours, so the sweep leaves it alone",
        )
    }
}
