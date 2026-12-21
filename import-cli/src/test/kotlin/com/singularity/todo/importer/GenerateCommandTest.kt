package com.singularity.todo.importer

import com.github.ajalt.clikt.core.parse
import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.JvmFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The `generate` command publishes a dataset at one path.
 *
 * Two runs of the same command to one path are two correct generations, and
 * neither of them may end with an error that belongs to the other one. The
 * check of a dataset happens under the publication lock, on the bytes that
 * are about to be published: a run that checked the published paths
 * *afterwards* would read the other run's archive next to its own sidecar and
 * report a failure that never happened.
 */
class GenerateCommandTest {
    @Test
    fun `two concurrent generations of one output both succeed`() =
        runTest {
            val dir =
                File("build/tmp/generate-command-test").apply {
                    deleteRecursively()
                    mkdirs()
                }
            val output = File(dir, "dataset.zip").path

            val outcomes =
                listOf(1L, 2L)
                    .map { seed ->
                        async(Dispatchers.Default) {
                            runCatchingCancellable {
                                GenerateCommand()
                                    .parse(
                                        listOf(
                                            "--output",
                                            output,
                                            "--seed",
                                            seed.toString(),
                                            "--tasks",
                                            "20",
                                        ),
                                    )
                            }
                        }
                    }.awaitAll()

            outcomes.forEach { outcome ->
                assertTrue(
                    outcome.isSuccess,
                    "a concurrent generation must not fail: ${outcome.exceptionOrNull()}",
                )
            }
            val read = JvmBackupCodec().import(output, JvmFileSystem()).getOrThrow()
            SyntheticBackupArchive.verifyDatasetBytes(
                read.manifestBytes,
                read.payloadEntries.getValue(BackupFormat.ENTRY_JSON_PAYLOAD),
            )
        }
}
