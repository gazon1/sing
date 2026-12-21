package com.singularity.todo.core.backup

/**
 * Where the payload of an archive is, by the archive's own words.
 *
 * ## What is at stake
 *
 * An archive carries its payload in an entry, and the name of that entry is
 * part of the container's layout: the archives of v1 carry it in
 * `payload.json`, the archives of v2 carry it in `payload.pb`. The container
 * version says which layout the archive is in, and the manifest says which
 * encoding the bytes are in — and the two of them together say where the
 * payload is.
 *
 * ## Why the manifest decides
 *
 * The bytes are never sniffed. An archive that carries Protobuf under the name
 * `payload.json` is the archive the rollout wrote, and it is read as Protobuf
 * because its manifest says `protobuf` — not because the reader looked at the
 * bytes and guessed. A guess is wrong the moment the format is not the one the
 * guess expects, and a payload read as the wrong format is not a payload that
 * fails to read: it is rows that come back with the wrong values in them.
 *
 * ## The table it holds
 *
 * | container | encoding | the entry the payload is in |
 * |---|---|---|
 * | v1 | json, or none | `payload.json` |
 * | v1 | protobuf | `payload.json` — the archives of the rollout |
 * | v2 | protobuf | `payload.pb` |
 * | v2 | json | refused: the layout of v2 has no JSON payload |
 *
 * There is no fallback: an archive whose expected entry is not there is
 * refused, and an archive that carries the payload under both names is refused
 * as the ambiguous thing it is — picking one of the two would be a guess.
 */
internal object BackupPayloadLocator {
    /**
     * The entry the archive's payload is in, by the manifest's own words.
     *
     * The container version is checked first: an archive of a version this
     * build does not read is refused before the question of its entries is
     * asked, and the refusal is the one of the version.
     */
    fun expectedEntry(manifest: BackupManifest): String {
        if (!BackupFormat.containerVersionIsSupported(manifest.formatVersion)) {
            throw BackupPayloadError.UnsupportedFormatVersion(
                manifest.formatVersion,
                BackupFormat.FORMAT_VERSION,
            )
        }
        if (manifest.formatVersion == BackupFormat.LEGACY_FORMAT_VERSION) {
            // The layout of v1 has one entry for the payload, and it holds
            // both encodings: the JSON of the old archives and the Protobuf
            // of the ones the rollout wrote. Which of the two it is, the
            // manifest says — not the name of the entry.
            return BackupFormat.ENTRY_JSON_PAYLOAD
        }
        // The layout of v2 has one payload entry too, and it is the entry of
        // the Protobuf payload. A JSON payload in this layout is a promise the
        // layout does not keep, and it is refused rather than read.
        if (manifest.payloadEncoding != BackupPayloadEncoding.PROTOBUF.wireName) {
            throw BackupPayloadError.UnsupportedContainerEncoding(
                manifest.formatVersion,
                manifest.payloadEncoding,
            )
        }
        return BackupFormat.ENTRY_PROTOBUF_PAYLOAD
    }

    /**
     * The payload of the archive, by the manifest's own words.
     *
     * @param manifest the manifest of the archive.
     * @param payloadEntries the payload entries the archive carries, by name.
     */
    fun payloadBytes(
        manifest: BackupManifest,
        payloadEntries: Map<String, ByteArray>,
    ): ByteArray {
        // The version of the container is asked first: an archive of a version
        // this build does not read is refused as that, whatever it carries.
        val expected = expectedEntry(manifest)
        // An archive that carries its payload under both names does not say
        // which one it is, and picking one of them would be a guess about
        // which half of the archive is the payload.
        if (payloadEntries.size > 1) {
            throw BackupPayloadError.AmbiguousPayloadEntries(payloadEntries.keys.sorted())
        }
        return payloadEntries[expected]
            ?: throw BackupPayloadError.MissingPayloadEntry(expected)
    }
}
