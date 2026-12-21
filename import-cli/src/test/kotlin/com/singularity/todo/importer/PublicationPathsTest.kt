package com.singularity.todo.importer

import com.singularity.todo.core.files.FileSystem
import com.singularity.todo.core.files.JvmFileSystem
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The cleanup of the paths a publication staged.
 *
 * The staged files are this invocation's own, and they are the only thing a
 * failed publication leaves behind. A cleanup that fails quietly leaves them
 * on the disk without saying so, which is the thing the next reader trips
 * over — so the failure has to reach the caller.
 */
class PublicationPathsTest {
    @Test
    fun `a staged path that cannot be removed is reported`() =
        runTest {
            val dir = workDir()
            val staged = File(dir, "staged.tmp")
            staged.mkdirs()
            File(staged, "payload.json").writeText("{}")

            val failure =
                assertFailsWith<IOException> {
                    PublicationPaths.deleteStaged(JvmFileSystem(), staged.path, removeTree = { false })
                }

            assertTrue(failure.message.orEmpty().contains(staged.path), "the failure has to name the path")
            assertTrue(staged.exists(), "the path is still there — that is what the failure is about")
        }

    @Test
    fun `a staged tree is removed as a tree`() =
        runTest {
            val dir = workDir()
            val staged = File(dir, "staged.tmp")
            staged.mkdirs()
            File(staged, "payload.json").writeText("{}")

            PublicationPaths.deleteStaged(JvmFileSystem(), staged.path)

            assertFalse(staged.exists(), "the staged tree has to be gone")
        }

    @Test
    fun `one path that cannot be removed does not keep the others from being cleaned`() =
        runTest {
            val dir = workDir()
            val stuck = File(dir, "stuck.tmp")
            stuck.mkdirs()
            File(stuck, "payload.json").writeText("{}")
            val other = File(dir, "other.tmp")
            other.writeText("{}")

            val failure =
                assertFailsWith<IOException> {
                    PublicationPaths.deleteStaged(JvmFileSystem(), stuck.path, other.path, removeTree = { false })
                }

            assertTrue(failure.message.orEmpty().contains(stuck.path), "the failure has to name the path")
            assertFalse(other.exists(), "every path of the invocation is cleaned")
        }

    @Test
    fun `every failed cleanup is reported`() =
        runTest {
            val dir = workDir()
            val first = File(dir, "first.tmp")
            first.mkdirs()
            File(first, "payload.json").writeText("{}")
            val second = File(dir, "second.tmp")
            second.mkdirs()
            File(second, "payload.json").writeText("{}")

            val failure =
                assertFailsWith<IOException> {
                    PublicationPaths.deleteStaged(JvmFileSystem(), first.path, second.path, removeTree = { false })
                }

            assertTrue(failure.message.orEmpty().contains(first.path), "the first failure is what the caller reads")
            assertTrue(
                failure.suppressed.any { it.message.orEmpty().contains(second.path) },
                "the other failure is reported beside it: ${failure.suppressed.toList()}",
            )
        }

    @Test
    fun `a removal that throws is reported`() =
        runTest {
            val dir = workDir()
            val staged = File(dir, "staged.tmp")
            staged.writeText("{}")
            val failing =
                object : FileSystem by JvmFileSystem() {
                    override suspend fun delete(path: String): Boolean =
                        throw IOException("injected: the removal failed")
                }

            val failure = assertFailsWith<IOException> { PublicationPaths.deleteStaged(failing, staged.path) }

            assertTrue(
                failure.message.orEmpty().contains("the removal failed"),
                "the failure of the removal is what the caller reads: $failure",
            )
            assertTrue(staged.exists(), "the path is still there — that is what the failure is about")
        }

    private fun workDir(): File =
        File("build/tmp/publication-paths-test").apply {
            deleteRecursively()
            mkdirs()
        }
}
