@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.singularity.todo.core.linkpreview

import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for [OkioPreviewImageStorage] against a **real** filesystem.
 *
 * The claims this storage makes — that a create-new write really refuses a taken id,
 * that a file written is a file on disk with the bytes that were given, that a deleted
 * file is gone — are claims about a filesystem, and a fake filesystem cannot make
 * them. So these tests run against the real one, in a directory that is thrown away
 * afterwards.
 *
 * The directory is unique per test: JUnit runs the methods of a class concurrently,
 * and two tests sharing a directory would race on the same files.
 */
@Tag("slow")
@Tag("slow:data")
class OkioPreviewImageStorageTest {
    private val fileSystem = FileSystem.SYSTEM

    private fun storage(): OkioPreviewImageStorage {
        val directory = Files.createTempDirectory("preview-image-test").toString().toPath()
        return OkioPreviewImageStorage(fileSystem = fileSystem, directory = directory)
    }

    @Test
    fun `a written image is on disk with the bytes that were given`() =
        runTest {
            val sut = storage()
            val bytes = byteArrayOf(1, 2, 3, 4, 5)

            assertTrue(sut.write("img-1", bytes))

            val path = sut.pathOf("img-1").toPath()
            assertTrue(sut.exists("img-1"))
            assertContentEquals(bytes, fileSystem.read(path) { readByteArray() })
        }

    @Test
    fun `a write under an id that is taken is refused and changes nothing`() =
        runTest {
            val sut = storage()
            assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))

            val accepted = sut.write("img-1", byteArrayOf(9, 9, 9))

            assertFalse(accepted, "a published id must not be overwritten")
            assertContentEquals(
                byteArrayOf(1, 2, 3),
                fileSystem.read(sut.pathOf("img-1").toPath()) { readByteArray() },
                "the refused write changed the file",
            )
        }

    @Test
    fun `a deleted image is gone and the delete says it was there`() =
        runTest {
            val sut = storage()
            sut.write("img-1", byteArrayOf(1, 2, 3))

            assertTrue(sut.delete("img-1"))
            assertFalse(sut.exists("img-1"))
        }

    @Test
    fun `deleting an image that is not there says so instead of pretending`() =
        runTest {
            val sut = storage()

            assertFalse(sut.delete("img-never-written"))
        }

    @Test
    fun `the listing reports every image with its size`() =
        runTest {
            val sut = storage()
            sut.write("img-1", ByteArray(10))
            sut.write("img-2", ByteArray(20))

            val listed = sut.list().associate { it.id to it.sizeBytes }

            assertEquals(setOf("img-1", "img-2"), listed.keys)
            assertEquals(10L, listed.getValue("img-1"))
            assertEquals(20L, listed.getValue("img-2"))
        }

    @Test
    fun `a file that is not an image is not listed as one`() =
        runTest {
            val sut = storage()
            sut.write("img-1", ByteArray(10))
            fileSystem.write(sut.pathOf("img-1").toPath().parent!! / "stray.txt") { writeUtf8("not an image") }

            val listed = sut.list().map { it.id }

            assertEquals(listOf("img-1"), listed)
        }
}
