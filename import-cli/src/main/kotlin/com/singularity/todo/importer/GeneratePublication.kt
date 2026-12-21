package com.singularity.todo.importer

import com.singularity.todo.core.serialization.StableJson
import java.io.File

/**
 * The published form of a generated dataset.
 *
 * The two forms publish differently, and the difference reaches further than
 * the write: the sidecar of the archive form lives next to the archive and
 * the sidecar of the directory form lives inside the directory. This class
 * holds those differences, so the command itself stays about the dataset.
 */
internal class GeneratePublication(private val output: String, private val asDirectory: Boolean) {
    /**
     * Where the sidecar of this output lives.
     *
     * The directory form keeps its sidecar inside the directory: the whole
     * form is published in one move. The archive form keeps it next to the
     * archive, named after the *whole* output: `dataset.zip` gets
     * `dataset.zip.manifest.json` and `dataset` gets
     * `dataset.manifest.json`.
     *
     * The name is built from the whole output on purpose. A name that drops the
     * extension gives two different outputs one sidecar — `dataset.zip` and
     * `dataset` would both write `dataset.manifest.json` — and two runs that
     * write the same sidecar are two publications of one path that do not know
     * they are one publication.
     */
    val sidecarPath: String =
        if (asDirectory) {
            File(output, SIDECAR_NAME).path
        } else {
            output + ".manifest.json"
        }

    /**
     * The sidecar: the generator's own record of what it made.
     *
     * It carries the resolved params, the seed, the actual counts and the
     * checksum of the payload it is published with — so it is built before
     * the publication and travels with the dataset it describes.
     */
    fun sidecarBytes(
        archive: SyntheticArchive,
        configVersion: Int? = null,
    ): ByteArray =
        StableJson
            .encodeToString(
                GenerateManifest.serializer(),
                SyntheticBackupArchive.buildSidecar(archive, configVersion),
            ).encodeToByteArray()
}
