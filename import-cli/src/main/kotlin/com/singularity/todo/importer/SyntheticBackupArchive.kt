package com.singularity.todo.importer

import com.singularity.todo.core.backup.BackupDomain
import com.singularity.todo.core.backup.BackupManifest
import com.singularity.todo.core.backup.BackupPayload
import com.singularity.todo.core.serialization.StableJson

/** The name of the generator's own record of what it made, next to the dataset. */
const val SIDECAR_NAME = "dataset.json"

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

    /** The publisher every write goes through. */
    private val publisher = SyntheticDatasetPublisher()

    /**
     * Generates the dataset and builds the bytes of the archive it will be
     * published as.
     *
     * The archive holds the manifest and the payload, exactly as the app's own
     * export writes them, so the file that comes out can be restored by the
     * app without knowing anything about the generator.
     */
    fun prepare(params: GenerateParams): SyntheticArchive {
        val generated = SyntheticBackupGenerator.generate(params)
        SyntheticBackupValidator.validate(generated.payload)
        val prepared = preparator.prepare(generated)
        return SyntheticArchive(
            prepared.dataset,
            prepared.nativeManifest,
            prepared.payloadBytes,
            prepared.nativeManifestBytes,
        )
    }

    /**
     * Writes the dataset as a native backup archive.
     *
     * The archive is published in one step: the bytes are staged, verified and
     * then moved onto the destination, so the destination never holds a
     * half-written archive.
     */
    suspend fun write(
        params: GenerateParams,
        destination: String,
    ): SyntheticArchive {
        val archive = prepare(params)
        publisher.publishArchive(archive, destination)
        return archive
    }

    /**
     * Writes the dataset as a directory of two JSON files, instead of as an archive.
     *
     * ## Why this is not the archive path
     *
     * The backup archive budget belongs to what the *app* reads: a backup the
     * phone restores through the file picker. A dataset directory is not a backup
     * — the app cannot restore it, and nothing in the app reads it — so the
     * budget does not apply to it, and the two entries here are the same
     * `manifest.json` and `payload.json` the archive holds, written out
     * uncompressed and unbounded.
     *
     * The ceiling this removes is real: the 100k profile's task rows alone are
     * 98% of the archive budget, so the largest profile could carry no tag rows,
     * no notes and no checklist items at all (#3197).
     *
     * What stays true: the same generator, the same seed, the same bytes. The
     * payload written here is byte-for-byte the payload the archive form writes,
     * and the manifest is the same manifest — the checksum in it covers the same
     * bytes. A dataset and an archive of the same params are the same dataset.
     *
     * The sidecar, when one is given, is written into the directory: the whole
     * form appears at the destination in one move.
     */
    suspend fun writeDirectory(
        params: GenerateParams,
        destinationDir: String,
        sidecarBytes: ByteArray? = null,
    ): SyntheticArchive {
        val archive = prepare(params)
        publisher.publishDirectory(archive, destinationDir, sidecarBytes)
        return archive
    }

    /**
     * The check every published artifact goes through.
     *
     * The manifest must describe the payload it ships with — the checksum is
     * taken over exactly these bytes — and the payload must be a valid
     * dataset. The staged artifact is verified with it before it is
     * published.
     */
    fun verifyDatasetBytes(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
    ) {
        val decodedPayload = StableJson.decodeFromString(BackupPayload.serializer(), payloadBytes.decodeToString())
        BackupDomain
            .validateManifest(
                StableJson.decodeFromString(BackupManifest.serializer(), manifestBytes.decodeToString()),
                payloadBytes,
            ).getOrThrow()
        SyntheticBackupValidator.validate(decodedPayload)
    }

    /**
     * Checks that a sidecar describes the dataset it is published with.
     *
     * The sidecar carries the checksum of the payload it was written for, and
     * the manifest carries the checksum of the payload it ships with. The two
     * checksums are the same for one dataset, and different for two — so a
     * pair that does not match is a pair of two datasets, and a reader must
     * refuse it rather than use one half of it.
     *
     * The counts are checked against the payload as well: the sidecar says
     * how many rows the dataset holds, and the payload is what holds them.
     *
     * The two paths cannot be made atomic by one rename, so this is the
     * check that closes the gap a crash between the two renames leaves — and the
     * check every publication makes before it publishes anything.
     */
    fun verifySidecarMatches(
        manifestBytes: ByteArray,
        payloadBytes: ByteArray,
        sidecarBytes: ByteArray,
    ) {
        val manifest = StableJson.decodeFromString(BackupManifest.serializer(), manifestBytes.decodeToString())
        val sidecar = StableJson.decodeFromString(GenerateManifest.serializer(), sidecarBytes.decodeToString())
        require(sidecar.payloadChecksum == manifest.payloadChecksum) {
            "the sidecar describes a different dataset: " + sidecar.payloadChecksum +
                " != " + manifest.payloadChecksum
        }
        val counts =
            SyntheticBackupGenerator.actualCountsOf(
                StableJson.decodeFromString(BackupPayload.serializer(), payloadBytes.decodeToString()),
            )
        require(sidecar.actualCounts == counts) {
            "the sidecar counts do not match the payload it describes: " +
                sidecar.actualCounts + " != " + counts
        }
    }

    /**
     * The sidecar of a generated dataset.
     *
     * It is the generator's own record of what it made: the resolved params,
     * the seed, the counts of the payload and its checksum. The counts and
     * the checksum are taken from the payload the dataset is published with,
     * so the sidecar cannot describe a different dataset.
     */
    fun buildSidecar(
        archive: SyntheticArchive,
        configVersion: Int? = null,
    ): GenerateManifest =
        archive.dataset.manifest.copy(
            actualCounts = SyntheticBackupGenerator.actualCountsOf(archive.dataset.payload),
            schemaVersion = archive.manifest.schemaVersion,
            payloadChecksum = archive.manifest.payloadChecksum,
            configVersion = configVersion,
        )
}
