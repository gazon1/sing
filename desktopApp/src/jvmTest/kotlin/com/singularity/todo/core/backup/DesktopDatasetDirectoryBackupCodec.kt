package com.singularity.todo.core.backup

import com.singularity.todo.core.error.runCatchingCancellable
import com.singularity.todo.core.files.FileSource
import com.singularity.todo.core.files.FileSystem
import java.io.File

/**
 * Reads a generated dataset directory the way an archive reader reads an archive.
 *
 * This is the desktop test's own copy of the reader the shared module's
 * performance harness uses. The two copies are deliberately not shared: a test
 * helper that lives in a production source set is shipped to users who never
 * call it, and a test source set of one module is invisible to the test source
 * set of another. Fifty lines duplicated once is cheaper than either.
 *
 * The copy has its own name on purpose: two files in two modules that declare
 * the same fully qualified name make the architecture gate read one as a
 * dependency of the other.
 *
 * Everything the reader does is the production path: [BackupImporter]
 * validates the manifest, migrates the payload and applies the rows exactly as
 * it does for an archive. The codec only replaces the byte stream — an archive
 * is one file, a dataset directory is two (`manifest.json` and `payload.json`)
 * — and the archive budget, which is the app's ceiling for what *the app*
 * reads, is not applied here (#3197).
 */
class DesktopDatasetDirectoryBackupCodec(private val directory: File) : BackupCodec {
    override suspend fun export(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        payloadEntryName: String,
        attachments: List<Pair<String, String>>,
        destPath: String,
        fs: FileSystem,
    ): Result<Unit> =
        Result.failure(
            UnsupportedOperationException(
                "a dataset directory is written by the generator, not exported here: ${directory.absolutePath}",
            ),
        )

    override suspend fun import(
        sourcePath: String,
        fs: FileSystem,
    ): Result<BackupCodec.CodecReadResult> = read()

    override suspend fun importFromSource(source: FileSource): Result<BackupCodec.CodecReadResult> = read()

    private fun read(): Result<BackupCodec.CodecReadResult> =
        runCatchingCancellable {
            val manifest = File(directory, BackupFormat.ENTRY_MANIFEST)
            val payload = File(directory, BackupFormat.ENTRY_JSON_PAYLOAD)
            check(manifest.isFile) {
                "the dataset directory has no ${BackupFormat.ENTRY_MANIFEST}: ${directory.absolutePath}"
            }
            check(payload.isFile) {
                "the dataset directory has no ${BackupFormat.ENTRY_JSON_PAYLOAD}: ${directory.absolutePath}"
            }
            BackupCodec.CodecReadResult(
                manifestBytes = manifest.readBytes(),
                payloadEntries = mapOf(BackupFormat.ENTRY_JSON_PAYLOAD to payload.readBytes()),
                attachments = emptyMap(),
            )
        }
}
