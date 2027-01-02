package com.singularity.todo.core.linkpreview

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The phone's own copy of the image-storage contract.
 *
 * ## Why this test is here
 *
 * `OkioPreviewImageStorage` is common code, and its contract test lives in `jvmTest`,
 * so the JVM lane proves it on the desktop. The phone runs the same class against the
 * same Okio filesystem, but on a directory the phone owns — and #4082/#4084 ask for
 * both supported platforms to be witnessed. Without this class the phone's half of the
 * contract is unproven: the storage could write into a directory the phone cannot use,
 * and only the phone would find out.
 *
 * The directory is the phone's own cache directory, and it is unique per test, so two
 * tests running at the same time cannot race on the same files.
 *
 * ## Why a JUnit4 class
 *
 * Robolectric is a JUnit4 runner and the class is discovered through the Vintage
 * engine. JUnit4 test methods return nothing, so `runTest` is called from a method
 * that returns nothing — a method written as `fun x() = runTest { }` returns a
 * `TestResult` and is never discovered.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidOkioPreviewImageStorageTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val fileSystem = FileSystem.SYSTEM

    /** A storage in a directory of the phone's own, thrown away after the test. */
    private fun storage(directoryName: String): OkioPreviewImageStorage {
        val directory = File(context.cacheDir, directoryName).apply { mkdirs() }
        return OkioPreviewImageStorage(
            fileSystem = fileSystem,
            directory = directory.absolutePath.toPath(),
        )
    }

    @Test
    fun aWrittenImageIsOnDiskWithTheBytesThatWereGiven() {
        runTest {
            val sut = storage("preview-image-write")
            val bytes = byteArrayOf(1, 2, 3, 4, 5)

            assertTrue(sut.write("img-1", bytes))

            assertTrue(sut.exists("img-1"))
            assertTrue(
                "the bytes on disk must be the bytes that were given",
                fileSystem.read(sut.pathOf("img-1").toPath()) { readByteArray() }.contentEquals(bytes),
            )
        }
    }

    @Test
    fun aWriteUnderAnIdThatIsTakenIsRefusedAndChangesNothing() {
        runTest {
            val sut = storage("preview-image-create-new")
            assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))

            assertFalse(sut.write("img-1", byteArrayOf(9, 9, 9)))

            assertTrue(
                "the refused write changed the file",
                fileSystem.read(sut.pathOf("img-1").toPath()) { readByteArray() }.contentEquals(byteArrayOf(1, 2, 3)),
            )
        }
    }

    @Test
    fun theListingSeesTheImagesAndTheSizesTheyHave() {
        runTest {
            val sut = storage("preview-image-list")
            assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))
            assertTrue(sut.write("img-2", byteArrayOf(1, 2, 3, 4)))

            val listed = sut.list().associateBy { it.id }

            assertEquals(setOf("img-1", "img-2"), listed.keys)
            assertEquals(3L, listed.getValue("img-1").sizeBytes)
            assertEquals(4L, listed.getValue("img-2").sizeBytes)
        }
    }

    @Test
    fun aDeletedImageIsGoneAndTheIdCanBeWrittenAgain() {
        runTest {
            val sut = storage("preview-image-delete")
            assertTrue(sut.write("img-1", byteArrayOf(1, 2, 3)))

            assertTrue(sut.delete("img-1"))
            assertFalse(sut.exists("img-1"))
            assertTrue(sut.list().none { it.id == "img-1" })

            assertTrue("the id must be usable again after the file is gone", sut.write("img-1", byteArrayOf(7)))
            assertTrue(sut.exists("img-1"))
        }
    }

    @Test
    fun aDeletedImageThatIsNotThereIsNotAFileThatWentAway() {
        runTest {
            val sut = storage("preview-image-delete-missing")

            assertFalse(sut.delete("img-never-written"))
        }
    }
}
