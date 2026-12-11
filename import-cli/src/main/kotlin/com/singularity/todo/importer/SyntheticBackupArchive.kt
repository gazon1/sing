package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupDomain
import com.singularity.todo.core.backup.BackupFormat
import com.singularity.todo.core.backup.BackupManifest
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.backup.JvmBackupCodec
import com.singularity.todo.core.files.JvmFileSystem
import com.singularity.todo.core.serialization.StableJson
import java.io.File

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
        return SyntheticArchive(prepared.dataset, prepared.nativeManifest, prepared.payloadBytes, prepared.nativeManifestBytes)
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
        val temp = java.nio.file.Files.createTempDirectory(parent.toPath(), "synthetic-dir-")
        try {
            java.nio.file.Files.write(temp.resolve(BackupFormat.ENTRY_MANIFEST), prepared.nativeManifestBytes)
            java.nio.file.Files.write(temp.resolve(BackupFormat.ENTRY_PAYLOAD), prepared.payloadBytes)
            java.nio.file.Files.move(temp, target.toPath())
        } catch (e: Exception) {
            temp.toFile().deleteRecursively()
            throw e
        }
        return SyntheticArchive(prepared.dataset, prepared.nativeManifest, prepared.payloadBytes, prepared.nativeManifestBytes)
    }
}
