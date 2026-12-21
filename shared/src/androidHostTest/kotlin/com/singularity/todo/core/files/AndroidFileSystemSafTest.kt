package com.singularity.todo.core.files

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.assertFailsWith

/**
 * The document branch of [AndroidFileSystem].
 *
 * The export publishes into a document of somebody else's provider, and two
 * things about that branch are the app's business and not the provider's: the
 * deletion of a document the export created and failed to fill, and the size
 * the provider reports for a document that is there.
 *
 * The provider below is the premise of these tests: a `content://` URI of an
 * authority that is registered answers, and one that refuses says so.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidFileSystemSafTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun delete_of_a_document_asks_the_provider_to_take_it_away() {
        runTest {
            val provider = Robolectric.setupContentProvider(SafProvider::class.java, AUTHORITY)
            val uri = Uri.parse("content://$AUTHORITY/document/1")

            val deleted = AndroidFileSystem(context).delete(uri.toString())

            assertTrue("a deleted document must be reported as deleted", deleted)
            assertEquals(listOf(uri.toString()), provider.deleted)
        }
    }

    @Test
    fun delete_of_a_document_the_provider_refuses_is_not_a_crash() {
        runTest {
            val provider = Robolectric.setupContentProvider(SafProvider::class.java, AUTHORITY)
            provider.refuseDeletion = true
            val uri = Uri.parse("content://$AUTHORITY/document/2")

            val deleted = AndroidFileSystem(context).delete(uri.toString())

            assertFalse("a provider that refuses the deletion must not be reported as deleted", deleted)
        }
    }

    @Test
    fun delete_of_a_local_file_still_removes_the_file() {
        runTest {
            val file = File(context.filesDir, "local-delete.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            val deleted = AndroidFileSystem(context).delete(file.absolutePath)

            assertTrue(deleted)
            assertFalse(file.exists())
        }
    }

    @Test
    fun stat_of_a_document_reports_the_size_the_provider_gives() {
        runTest {
            val provider = Robolectric.setupContentProvider(SafProvider::class.java, AUTHORITY)
            provider.documentSize = 4242L
            val uri = Uri.parse("content://$AUTHORITY/document/3")

            val stat = AndroidFileSystem(context).stat(uri.toString())

            assertEquals(4242L, stat?.sizeBytes)
        }
    }

    /**
     * A document nobody can open says so.
     *
     * The provider is not there, so there is no stream to write into — and
     * the export must hear that as a failure it can name, not as a null that
     * blows up later.
     */
    @Test
    fun openWrite_of_a_document_the_provider_cannot_open_says_so() {
        val uri = "content://missing.test/document/4"

        val error =
            assertFailsWith<FileNotFoundException> {
                AndroidFileSystem(context).openWrite(uri)
            }

        assertTrue(
            "the failure must name the document that could not be opened: ${error.message}",
            error.message?.contains(uri) == true,
        )
    }

    /**
     * A provider that answers, records the deletions it was asked for, and can
     * be told to refuse them.
     */
    class SafProvider : ContentProvider() {
        val deleted = mutableListOf<String>()
        var refuseDeletion = false
        var documentSize = 0L

        override fun onCreate(): Boolean = true

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            if (refuseDeletion) throw SecurityException("this provider does not delete")
            deleted += uri.toString()
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor =
            MatrixCursor(arrayOf("_display_name", "_size")).apply {
                addRow(listOf("backup.zip", documentSize))
            }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor? = null
    }

    private companion object {
        const val AUTHORITY = "saf.test"
    }
}
