package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.BackupManifest
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.JvmFileSystem
import java.io.File
import java.nio.file.Path

/**
 * The archive a generated dataset was written as.
 *
 * The bytes travel with it because the manifest is a checksum over the
 * payload: a caller that wants to report the archive it wrote has to report
 * the bytes the checksum was taken over.
 */
class SyntheticArchive(
    val dataset: GeneratedDataset,
    val manifest: BackupManifest,
    val payloadBytes: ByteArray,
    val manifestBytes: ByteArray,
)

/**
 * Writes a generated dataset as a native backup archive.
 */
object SyntheticBackupArchive {
    private val preparator = SyntheticBackupPreparator()

    private fun prepare(params: GenerateParams): PreparedDataset {
        val generated = SyntheticBackupGenerator.generate(params)
        SyntheticBackupValidator.validate(generated.payload)
        return preparator.prepare(generated)
    }

    /**
     * Generates the dataset, checks that it fits an archive, and writes it.
     */
    suspend fun write(
        params: GenerateParams,
        destination: String,
    ): SyntheticArchive {
        val prepared = prepare(params)
        SyntheticBackupValidator.ensureWithinArchiveBudget(prepared.payloadBytes, prepared.nativeManifestBytes)

        JvmBackupCodec()
            .export(prepared.nativeManifestBytes, prepared.payloadBytes, emptyList(), destination, JvmFileSystem())
            .getOrThrow()
        return SyntheticArchive(
            prepared.dataset,
            prepared.nativeManifest,
            prepared.payloadBytes,
            prepared.nativeManifestBytes,
        )
    }

    /**
     * Writes the dataset as a directory of two JSON files.
     */
    suspend fun writeDirectory(
        params: GenerateParams,
        destinationDir: String,
    ): SyntheticArchive {
        val prepared = prepare(params)

        val target = File(destinationDir)
        if (target.exists()) {
            throw IllegalArgumentException("destination directory already exists: $destinationDir")
        }
        val parent = target.parentFile ?: File(".")
        parent.mkdirs()
        val temp =
            java.nio.file.Files
                .createTempDirectory(parent.toPath(), "synthetic-dir-")
        writeDirectoryFiles(temp, prepared, target)
        return SyntheticArchive(
            prepared.dataset,
            prepared.nativeManifest,
            prepared.payloadBytes,
            prepared.nativeManifestBytes,
        )
    }

    /**
     * Writes the two files into the temporary directory and moves it into place.
     *
     * The directory is written under a temporary name and moved afterwards: a
     * caller that finds the destination either finds the whole archive or
     * nothing. A directory that was half written is not a directory the caller
     * asked for, so it goes, and the failure travels on.
     */
    private fun writeDirectoryFiles(
        temp: Path,
        prepared: PreparedDataset,
        target: File,
    ) {
        try {
            java.nio.file.Files
                .write(temp.resolve(BackupFormat.ENTRY_MANIFEST), prepared.nativeManifestBytes)
            java.nio.file.Files
                .write(temp.resolve(BackupFormat.ENTRY_PAYLOAD), prepared.payloadBytes)
            java.nio.file.Files
                .move(temp, target.toPath())
        } finally {
            // A directory that was half written is not a directory the caller
            // asked for: it goes. After the move the temporary path is gone,
            // and there is nothing left to delete.
            temp.toFile().deleteRecursively()
        }
    }
}
